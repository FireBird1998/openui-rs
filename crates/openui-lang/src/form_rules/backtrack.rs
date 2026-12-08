//! The core's counted matcher (#272): a backtracking matcher over UTF-16
//! units for the patterns the linear engine can't run (lookaround,
//! backreferences, `^`/`$` inside `(?m:…)`), written from the ECMAScript
//! specification's pattern semantics (22.2.2) with no flags but modifiers.
//!
//! The parser (`pattern.rs`) builds a [`Tree`] in an arena; [`compile`] turns
//! it into a flat program with an explicit task stack; [`run`] runs the
//! program with an explicit backtracking stack. Nothing recurses on the native
//! stack, so no pattern or value can deepen it.
//!
//! Two limits, both the caller's:
//! - **Steps.** Every instruction run is a step, inside a lookaround's body
//!   as anywhere else. So is every entry pushed onto or popped off the
//!   backtracking stack, every entry a finished lookaround looks past, every
//!   group a repetition forgets, every unit a backreference compares, and
//!   every start position tried. Each step is a bounded amount of work (a
//!   class test is a binary search over at most 32,768 ranges), so the steps
//!   bound the time. One step over the budget ends the match `OverBudget`.
//! - **Pushes.** The backtracking stack may hold at most this many entries at
//!   once ([`ENTRY_BYTES`] each); one more ends the match `OverBudget`. Its
//!   memory grows only to that cap, so the cap bounds the matcher's memory
//!   apart from the program, its registers and the value's units, which the
//!   size limit and the value bound.
//!
//! The backtracking stack holds choices still to try, the old value of every
//! register written (so backtracking restores captures and loop counters
//! exactly), lookaround markers, and the next start position to search from.

use super::units::{UnitSet, canonicalize};

/// One node of a parsed pattern. Children are indices into [`Tree::nodes`].
#[derive(Debug)]
pub(super) enum Node {
    /// One unit in the set (already case-closed and complemented).
    Set(UnitSet),
    Assert(Assertion),
    /// `\N` or `\k<name>`, case-insensitive inside `(?i:…)`.
    Backref {
        reference: Reference,
        ignore_case: bool,
    },
    /// A group's alternatives, each a sequence of terms. `captures` is the
    /// half-open range of the capturing groups it holds, itself included.
    Group {
        kind: GroupKind,
        alternatives: Vec<Vec<usize>>,
        captures: (usize, usize),
    },
    /// `body` repeated `min` to `max` times (`max` of `u64::MAX`: no maximum),
    /// forgetting the groups in `captures` at the start of each repetition.
    Repeat {
        min: u64,
        max: u64,
        greedy: bool,
        body: usize,
        captures: (usize, usize),
    },
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) enum Assertion {
    /// `^`: the start of the value.
    Start,
    /// `$`: the end of the value.
    End,
    /// `^` inside `(?m:…)`: the start, or just after a line terminator.
    LineStart,
    /// `$` inside `(?m:…)`: the end, or just before a line terminator.
    LineEnd,
    /// `\b`, with ASCII word characters.
    Boundary,
    /// `\B`.
    NotBoundary,
}

#[derive(Debug)]
pub(super) enum Reference {
    /// `\N`: group N (1-based).
    Number(usize),
    /// `\k<name>`: every group with this name id (ES2025 lets a name repeat
    /// in different alternatives; at most one of them is ever set).
    Name(usize),
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) enum GroupKind {
    Plain,
    /// A capturing group, numbered from 1.
    Capture(usize),
    Look {
        behind: bool,
        negate: bool,
    },
}

/// A parsed pattern: the arena, its root (a plain group), how many groups
/// capture, and for each name id the groups that bear it.
#[derive(Debug)]
pub(super) struct Tree {
    pub(super) nodes: Vec<Node>,
    pub(super) root: usize,
    pub(super) groups: usize,
    pub(super) named: Vec<Vec<usize>>,
    /// What the parser charged the size limit for this tree: its own bytes
    /// and, from [`Charge`], everything [`compile`] and [`run`] will hold
    /// for it.
    /// Tests compare it with what the program holds.
    #[cfg(test)]
    pub(super) bytes: usize,
    /// The compile's exact sizes, reserved before it starts.
    pub(super) charge: Charge,
}

/// What one part of a tree costs the compile and the matcher: instructions,
/// sets, compile tasks, labels and registers. The parser adds each part's
/// charge as it builds it, so the size limit holds the program, its
/// registers and the compile's own work too, not only the tree. [`compile`]
/// reserves the instructions, sets and labels exactly; its task stack holds
/// only what is left to compile and grows to at most twice the tasks charged.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub(super) struct Charge {
    pub(super) insts: usize,
    pub(super) sets: usize,
    pub(super) tasks: usize,
    pub(super) labels: usize,
    pub(super) registers: usize,
}

impl Charge {
    /// A set, an assertion or a reference: one instruction.
    pub(super) const ATOM: Charge = Charge {
        insts: 1,
        sets: 0,
        tasks: 2,
        labels: 0,
        registers: 0,
    };
    /// A set's own charge on top of [`Charge::ATOM`].
    pub(super) const SET: Charge = Charge {
        insts: 0,
        sets: 1,
        tasks: 0,
        labels: 0,
        registers: 0,
    };
    /// Each `|`: a choice, a jump past the rest and a label.
    pub(super) const ALTERNATIVE: Charge = Charge {
        insts: 2,
        sets: 0,
        tasks: 3,
        labels: 1,
        registers: 0,
    };
    /// A repetition: four instructions, two labels, a count and a start.
    pub(super) const REPEAT: Charge = Charge {
        insts: 4,
        sets: 0,
        tasks: 7,
        labels: 2,
        registers: 2,
    };
    /// A name's register, the last group of that name to close.
    pub(super) const NAME: Charge = Charge {
        insts: 0,
        sets: 0,
        tasks: 0,
        labels: 0,
        registers: 1,
    };
    /// The whole pattern: its group and the final match.
    pub(super) const ROOT: Charge = Charge {
        insts: 1,
        sets: 0,
        tasks: 3,
        labels: 1,
        registers: 0,
    };

    /// A group of `kind`, apart from its `|`s.
    pub(super) fn group(kind: GroupKind) -> Charge {
        let (insts, labels, registers) = match kind {
            GroupKind::Plain => (0, 1, 0),
            GroupKind::Capture(_) => (2, 1, 3),
            GroupKind::Look { .. } => (2, 2, 0),
        };
        Charge {
            insts,
            sets: 0,
            tasks: 1 + insts + labels,
            labels,
            registers,
        }
    }

    pub(super) fn add(&mut self, other: Charge) {
        self.insts = self.insts.saturating_add(other.insts);
        self.sets = self.sets.saturating_add(other.sets);
        self.tasks = self.tasks.saturating_add(other.tasks);
        self.labels = self.labels.saturating_add(other.labels);
        self.registers = self.registers.saturating_add(other.registers);
    }

    /// The bytes this charge stands for. Tasks count twice: a node's tasks
    /// sit in a short list before they join the compile's stack.
    pub(super) fn bytes(self) -> usize {
        let each = [
            (self.insts, std::mem::size_of::<Inst>()),
            (self.sets, std::mem::size_of::<UnitSet>()),
            (self.tasks, 2 * std::mem::size_of::<Task>()),
            (self.labels, std::mem::size_of::<u32>()),
            (self.registers, std::mem::size_of::<u64>()),
        ];
        each.iter().fold(0usize, |sum, &(n, size)| {
            sum.saturating_add(n.saturating_mul(size))
        })
    }
}

/// What a match came to.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) enum Ran {
    Matches,
    NoMatch,
    OverBudget,
}

/// What a match used: the steps it counted and the most entries its
/// backtracking stack held at once.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub(super) struct Used {
    pub(super) steps: u64,
    pub(super) pushes: u64,
}

/// The bytes one backtracking entry takes.
pub(super) const ENTRY_BYTES: usize = std::mem::size_of::<Entry>();

/// A register's value when nothing is in it (an unset capture).
const NONE: u64 = u64::MAX;

/// One instruction. Addresses and registers are indices into the program's
/// instructions and registers; group `g` (1-based) keeps its start, end and
/// the position it was entered at in registers `3(g−1)` to `3(g−1)+2`.
#[derive(Clone, Copy, Debug)]
enum Inst {
    /// Consume one unit in set `set`, leftward when `backward`.
    Set {
        set: u32,
        backward: bool,
    },
    Assert(Assertion),
    /// Match the text `group` holds; with `by_name`, `group` is a name's
    /// register, which holds the last group of that name to close. A group
    /// not set, or no group, matches empty.
    Backref {
        group: u32,
        by_name: bool,
        ignore_case: bool,
        backward: bool,
    },
    /// Go on, keeping `alternative` as a choice to try if this fails.
    Split {
        alternative: u32,
    },
    Jump(u32),
    /// Note where group `group` was entered.
    Open {
        group: u32,
    },
    /// Set group `group` from where it was entered to here, and, if it is
    /// named, the name's register `name` to it (`u32::MAX`: no name).
    Close {
        group: u32,
        backward: bool,
        name: u32,
    },
    /// Start a repetition at count 0.
    LoopInit {
        count: u32,
    },
    /// Decide whether to repeat again (`exit` leaves).
    LoopHead {
        count: u32,
        min: u64,
        max: u64,
        greedy: bool,
        exit: u32,
    },
    /// The start of one repetition: note where it starts, forget its groups.
    LoopBody {
        start: u32,
        from: u32,
        to: u32,
    },
    /// The end of one: fail if it matched empty once past the minimum, else
    /// count it and decide again at `head`.
    LoopTail {
        count: u32,
        start: u32,
        min: u64,
        head: u32,
    },
    /// Enter a lookaround; `cont` follows it.
    LookStart {
        negate: bool,
        cont: u32,
    },
    /// The innermost lookaround's body matched.
    LookEnd,
    Match,
}

/// One entry of the backtracking stack.
#[derive(Clone, Copy, Debug)]
enum Entry {
    /// A choice: resume at `pc` and `pos`.
    Branch { pc: u32, pos: usize },
    /// A register's value before it was written.
    Restore { reg: u32, old: u64 },
    /// A lookaround in progress, entered at `pos`; `cont` follows it.
    Look { negate: bool, cont: u32, pos: usize },
    /// The search started at `pos`; if it fails, start at the next unit.
    Next { pos: usize },
}

/// A compiled pattern.
pub(super) struct Program {
    insts: Vec<Inst>,
    sets: Vec<UnitSet>,
    registers: usize,
}

/// One piece of work for the compiler.
enum Task {
    Node {
        id: usize,
        backward: bool,
    },
    Emit(Inst),
    /// Bind a label to the next instruction's address.
    Bind(u32),
}

/// Labels are bound after the instructions that name them are emitted, so
/// those instructions hold label numbers until [`compile`] resolves them.
struct Labels(Vec<u32>);

impl Labels {
    fn new_label(&mut self) -> u32 {
        self.0.push(u32::MAX);
        (self.0.len() - 1) as u32
    }
}

/// Compile `tree`, or `None` when the program would need more than
/// `u32::MAX` instructions, registers, sets or reference lists (no size
/// limit lets a tree that large through).
pub(super) fn compile(tree: Tree) -> Option<Program> {
    let Tree {
        mut nodes,
        root,
        groups,
        named,
        #[cfg(test)]
            bytes: _,
        charge,
    } = tree;
    let small = |n: usize| u32::try_from(n).ok();
    // Each name's register follows the groups' registers; each named group
    // knows its name's.
    let first_name = groups.checked_mul(3)?;
    let mut name_of = vec![u32::MAX; groups.checked_add(1)?];
    for (id, bearers) in named.iter().enumerate() {
        let register = small(first_name.checked_add(id)?)?;
        for &group in bearers {
            if let Some(slot) = name_of.get_mut(group) {
                *slot = register;
            }
        }
    }
    let mut program = Program {
        insts: Vec::with_capacity(charge.insts),
        sets: Vec::with_capacity(charge.sets),
        registers: first_name.checked_add(named.len())?,
    };
    drop(named);
    let mut labels = Labels(Vec::with_capacity(charge.labels));
    // The task stack holds only what is still to compile, so it grows on
    // demand: by doubling, to at most twice the tasks charged for it.
    let mut tasks = Vec::new();
    tasks.extend([
        Task::Emit(Inst::Match),
        Task::Node {
            id: root,
            backward: false,
        },
    ]);
    while let Some(task) = tasks.pop() {
        let (id, backward) = match task {
            Task::Emit(inst) => {
                program.insts.push(inst);
                continue;
            }
            Task::Bind(label) => {
                labels.0[label as usize] = small(program.insts.len())?;
                continue;
            }
            Task::Node { id, backward } => (id, backward),
        };
        // Each node is compiled once, so it can be taken out of the arena.
        let mut sequence: Vec<Task> = Vec::new();
        match std::mem::take(&mut nodes[id]) {
            Node::Set(set) => {
                let index = small(program.sets.len())?;
                program.sets.push(set);
                sequence.push(Task::Emit(Inst::Set {
                    set: index,
                    backward,
                }));
            }
            Node::Assert(assertion) => sequence.push(Task::Emit(Inst::Assert(assertion))),
            Node::Backref {
                reference,
                ignore_case,
            } => {
                // The parser makes `\N` a reference only for a group the
                // pattern has, and `\k<name>` only for a name it has; any
                // other (group 0, or no register) matches empty.
                let (group, by_name) = match reference {
                    Reference::Number(group) if (1..=groups).contains(&group) => {
                        (small(group)?, false)
                    }
                    Reference::Number(_) => (0, false),
                    Reference::Name(name) => {
                        match first_name
                            .checked_add(name)
                            .filter(|&r| r < program.registers)
                        {
                            Some(register) => (small(register)?, true),
                            None => (0, false),
                        }
                    }
                };
                sequence.push(Task::Emit(Inst::Backref {
                    group,
                    by_name,
                    ignore_case,
                    backward,
                }));
            }
            Node::Group {
                kind,
                alternatives,
                captures: _,
            } => {
                // A lookaround's body runs in its own direction; any other
                // group's in the direction around it.
                let inner = match kind {
                    GroupKind::Look { behind, .. } => behind,
                    _ => backward,
                };
                let mut end = None;
                match kind {
                    GroupKind::Plain => {}
                    GroupKind::Capture(group) => sequence.push(Task::Emit(Inst::Open {
                        group: small(group)?,
                    })),
                    GroupKind::Look { negate, .. } => {
                        let cont = labels.new_label();
                        end = Some(cont);
                        sequence.push(Task::Emit(Inst::LookStart { negate, cont }));
                    }
                }
                let last = alternatives.len().saturating_sub(1);
                let done = labels.new_label();
                for (i, terms) in alternatives.into_iter().enumerate() {
                    let next = (i < last).then(|| labels.new_label());
                    if let Some(alternative) = next {
                        sequence.push(Task::Emit(Inst::Split { alternative }));
                    }
                    // Leftward, a sequence's last term is matched first.
                    let terms = terms.into_iter().map(|id| Task::Node {
                        id,
                        backward: inner,
                    });
                    if inner {
                        sequence.extend(terms.rev());
                    } else {
                        sequence.extend(terms);
                    }
                    if let Some(alternative) = next {
                        sequence.push(Task::Emit(Inst::Jump(done)));
                        sequence.push(Task::Bind(alternative));
                    }
                }
                sequence.push(Task::Bind(done));
                match kind {
                    GroupKind::Plain => {}
                    GroupKind::Capture(group) => sequence.push(Task::Emit(Inst::Close {
                        group: small(group)?,
                        backward,
                        name: name_of.get(group).copied().unwrap_or(u32::MAX),
                    })),
                    GroupKind::Look { .. } => {
                        sequence.push(Task::Emit(Inst::LookEnd));
                        sequence.extend(end.map(Task::Bind));
                    }
                }
            }
            Node::Repeat {
                min,
                max,
                greedy,
                body,
                captures: (from, to),
            } => {
                let count = small(program.registers)?;
                let start = small(program.registers.checked_add(1)?)?;
                program.registers = program.registers.checked_add(2)?;
                let (head, exit) = (labels.new_label(), labels.new_label());
                sequence.extend([
                    Task::Emit(Inst::LoopInit { count }),
                    Task::Bind(head),
                    Task::Emit(Inst::LoopHead {
                        count,
                        min,
                        max,
                        greedy,
                        exit,
                    }),
                    Task::Emit(Inst::LoopBody {
                        start,
                        from: small(from)?,
                        to: small(to)?,
                    }),
                    Task::Node { id: body, backward },
                    Task::Emit(Inst::LoopTail {
                        count,
                        start,
                        min,
                        head,
                    }),
                    Task::Bind(exit),
                ]);
            }
        }
        tasks.extend(sequence.into_iter().rev());
    }
    small(program.insts.len())?;
    small(program.registers)?;
    let at = |label: u32| labels.0[label as usize];
    for inst in &mut program.insts {
        match inst {
            Inst::Split { alternative } => *alternative = at(*alternative),
            Inst::Jump(target) => *target = at(*target),
            Inst::LoopHead { exit, .. } => *exit = at(*exit),
            Inst::LoopTail { head, .. } => *head = at(*head),
            Inst::LookStart { cont, .. } => *cont = at(*cont),
            _ => {}
        }
    }
    Some(program)
}

impl Default for Node {
    fn default() -> Self {
        Node::Set(UnitSet::default())
    }
}

/// The matcher hit one of its limits.
struct Over;

#[cfg(test)]
thread_local! {
    /// Groups the matcher has looked at, to show each step's work is bounded.
    static EXAMINED: std::cell::Cell<u64> = const { std::cell::Cell::new(0) };
}

impl Program {
    /// The heap the program holds: its instructions, sets, references and
    /// registers (one `u64` each, held by the matcher).
    #[cfg(test)]
    fn heap_bytes(&self) -> usize {
        self.insts.capacity() * std::mem::size_of::<Inst>()
            + self
                .sets
                .iter()
                .map(|set| std::mem::size_of_val(set.ranges()))
                .sum::<usize>()
            + self.sets.capacity() * std::mem::size_of::<UnitSet>()
            + self.registers * 8
    }
}

struct Vm<'a> {
    program: &'a Program,
    input: &'a [u16],
    regs: Vec<u64>,
    stack: Vec<Entry>,
    steps: u64,
    budget: u64,
    cap: usize,
    peak: usize,
}

/// Whether `program` matches anywhere in `input` (UTF-16 units), as
/// JavaScript's `RegExp.prototype.test` with no flags, within `budget` steps
/// and `cap` backtracking entries at once.
pub(super) fn run(program: &Program, input: &[u16], budget: u64, cap: u64) -> (Ran, Used) {
    let mut vm = Vm {
        program,
        input,
        regs: vec![NONE; program.registers],
        stack: Vec::new(),
        steps: 0,
        budget,
        cap: usize::try_from(cap).unwrap_or(usize::MAX),
        peak: 0,
    };
    let ran = match vm.search() {
        Ok(true) => Ran::Matches,
        Ok(false) => Ran::NoMatch,
        Err(Over) => Ran::OverBudget,
    };
    let used = Used {
        steps: vm.steps,
        pushes: vm.peak as u64,
    };
    (ran, used)
}

fn is_line_terminator(unit: u16) -> bool {
    matches!(unit, 0x0A | 0x0D | 0x2028 | 0x2029)
}

fn is_word(unit: u16) -> bool {
    matches!(unit, 0x30..=0x39 | 0x41..=0x5A | 0x5F | 0x61..=0x7A)
}

impl Vm<'_> {
    /// Count one step.
    fn step(&mut self) -> Result<(), Over> {
        if self.steps >= self.budget {
            // Counted, so the usage shows the step that went over.
            self.steps = self.steps.saturating_add(1);
            return Err(Over);
        }
        self.steps += 1;
        Ok(())
    }

    /// Push one entry, a step, within the cap. The stack grows to the cap at
    /// most, never past it.
    fn push(&mut self, entry: Entry) -> Result<(), Over> {
        self.step()?;
        let len = self.stack.len();
        if len >= self.cap {
            return Err(Over);
        }
        if len == self.stack.capacity() {
            let want = len.saturating_mul(2).max(16).min(self.cap);
            self.stack.reserve_exact(want - len);
        }
        self.stack.push(entry);
        self.peak = self.peak.max(len + 1);
        Ok(())
    }

    /// Write a register, keeping its old value to restore on backtracking.
    fn write(&mut self, reg: u32, value: u64) -> Result<(), Over> {
        let old = self.regs[reg as usize];
        self.push(Entry::Restore { reg, old })?;
        self.regs[reg as usize] = value;
        Ok(())
    }

    /// The text group `group` (1-based) holds, if it is set (group 0: none).
    fn captured(&self, group: u32) -> Option<(usize, usize)> {
        #[cfg(test)]
        EXAMINED.with(|examined| examined.set(examined.get() + 1));
        let base = 3 * (group as usize).checked_sub(1)?;
        let (start, end) = (self.regs[base], self.regs[base + 1]);
        (start != NONE && end != NONE).then_some((start as usize, end as usize))
    }

    /// Pop entries until a choice resumes: its address and position, or
    /// `None` when no start position is left.
    fn backtrack(&mut self) -> Result<Option<(usize, usize)>, Over> {
        loop {
            let Some(entry) = self.stack.pop() else {
                return Ok(None);
            };
            self.step()?;
            match entry {
                Entry::Restore { reg, old } => self.regs[reg as usize] = old,
                Entry::Branch { pc, pos } => return Ok(Some((pc as usize, pos))),
                // A positive lookaround's body failed, so it fails.
                Entry::Look { negate: false, .. } => {}
                // A negative one's body failed, so it holds.
                Entry::Look {
                    negate: true,
                    cont,
                    pos,
                } => return Ok(Some((cont as usize, pos))),
                Entry::Next { pos } => {
                    if pos >= self.input.len() {
                        return Ok(None);
                    }
                    self.push(Entry::Next { pos: pos + 1 })?;
                    return Ok(Some((0, pos + 1)));
                }
            }
        }
    }

    fn search(&mut self) -> Result<bool, Over> {
        let (mut pc, mut pos) = (0usize, 0usize);
        self.push(Entry::Next { pos: 0 })?;
        loop {
            self.step()?;
            if self.execute(&mut pc, &mut pos)? {
                continue;
            }
            if pc == usize::MAX {
                return Ok(true);
            }
            match self.backtrack()? {
                Some((to, at)) => (pc, pos) = (to, at),
                None => return Ok(false),
            }
        }
    }

    /// Run the instruction at `pc`: `true` to go on, `false` to backtrack
    /// (or, with `pc` set to `usize::MAX`, the whole pattern matched).
    fn execute(&mut self, pc: &mut usize, pos: &mut usize) -> Result<bool, Over> {
        let program = self.program;
        let input = self.input;
        match program.insts[*pc] {
            Inst::Set { set, backward } => {
                let unit = if backward {
                    pos.checked_sub(1).map(|i| input[i])
                } else {
                    input.get(*pos).copied()
                };
                if !unit.is_some_and(|unit| program.sets[set as usize].contains(unit)) {
                    return Ok(false);
                }
                if backward {
                    *pos -= 1;
                } else {
                    *pos += 1;
                }
            }
            Inst::Assert(assertion) => {
                let before = pos.checked_sub(1).map(|i| input[i]);
                let after = input.get(*pos).copied();
                let holds = match assertion {
                    Assertion::Start => before.is_none(),
                    Assertion::End => after.is_none(),
                    Assertion::LineStart => before.is_none_or(is_line_terminator),
                    Assertion::LineEnd => after.is_none_or(is_line_terminator),
                    Assertion::Boundary | Assertion::NotBoundary => {
                        let boundary = before.is_some_and(is_word) != after.is_some_and(is_word);
                        boundary == (assertion == Assertion::Boundary)
                    }
                };
                if !holds {
                    return Ok(false);
                }
            }
            Inst::Backref {
                group,
                by_name,
                ignore_case,
                backward,
            } => {
                // One group looked at: a name's register says which.
                let group = if by_name {
                    u32::try_from(self.regs[group as usize]).unwrap_or(0)
                } else {
                    group
                };
                if let Some((start, end)) = self.captured(group) {
                    let len = end - start;
                    let at = if backward {
                        match pos.checked_sub(len) {
                            Some(at) => at,
                            None => return Ok(false),
                        }
                    } else if input.len() - *pos >= len {
                        *pos
                    } else {
                        return Ok(false);
                    };
                    for i in 0..len {
                        self.step()?;
                        let (a, b) = (input[start + i], input[at + i]);
                        let same = a == b || (ignore_case && canonicalize(a) == canonicalize(b));
                        if !same {
                            return Ok(false);
                        }
                    }
                    *pos = if backward { at } else { at + len };
                }
            }
            Inst::Split { alternative } => self.push(Entry::Branch {
                pc: alternative,
                pos: *pos,
            })?,
            Inst::Jump(target) => {
                *pc = target as usize;
                return Ok(true);
            }
            Inst::Open { group } => self.write(3 * (group - 1) + 2, *pos as u64)?,
            Inst::Close {
                group,
                backward,
                name,
            } => {
                let base = 3 * (group - 1);
                let entered = self.regs[base as usize + 2];
                let here = *pos as u64;
                let (start, end) = if backward {
                    (here, entered)
                } else {
                    (entered, here)
                };
                self.write(base, start)?;
                self.write(base + 1, end)?;
                if name != u32::MAX {
                    self.write(name, u64::from(group))?;
                }
            }
            Inst::LoopInit { count } => self.write(count, 0)?,
            Inst::LoopHead {
                count,
                min,
                max,
                greedy,
                exit,
            } => {
                let done = self.regs[count as usize];
                if done >= min {
                    if done >= max {
                        *pc = exit as usize;
                        return Ok(true);
                    }
                    if greedy {
                        self.push(Entry::Branch {
                            pc: exit,
                            pos: *pos,
                        })?;
                    } else {
                        self.push(Entry::Branch {
                            pc: *pc as u32 + 1,
                            pos: *pos,
                        })?;
                        *pc = exit as usize;
                        return Ok(true);
                    }
                }
            }
            Inst::LoopBody { start, from, to } => {
                self.write(start, *pos as u64)?;
                for group in from..to {
                    self.step()?;
                    if self.captured(group).is_some() {
                        let base = 3 * (group - 1);
                        self.write(base, NONE)?;
                        self.write(base + 1, NONE)?;
                    }
                }
            }
            Inst::LoopTail {
                count,
                start,
                min,
                head,
            } => {
                let done = self.regs[count as usize];
                if done >= min && self.regs[start as usize] == *pos as u64 {
                    return Ok(false);
                }
                self.write(count, done.saturating_add(1))?;
                *pc = head as usize;
                return Ok(true);
            }
            Inst::LookStart { negate, cont } => self.push(Entry::Look {
                negate,
                cont,
                pos: *pos,
            })?,
            Inst::LookEnd => return self.look_end(pc, pos),
            Inst::Match => {
                *pc = usize::MAX;
                return Ok(false);
            }
        }
        *pc += 1;
        Ok(true)
    }

    /// The innermost lookaround's body matched. Its marker is the topmost
    /// on the stack: a lookaround inside the body has finished, and taken
    /// its own marker with it. Looking down to it costs a step an entry.
    fn look_end(&mut self, pc: &mut usize, pos: &mut usize) -> Result<bool, Over> {
        let mut at = self.stack.len();
        let (negate, cont, entered) = loop {
            at = at.checked_sub(1).ok_or(Over)?;
            self.step()?;
            if let Entry::Look { negate, cont, pos } = self.stack[at] {
                break (negate, cont, pos);
            }
        };
        if negate {
            // The body matched, so the assertion fails: undo the body's
            // writes, drop its choices and the marker, then backtrack.
            while self.stack.len() > at {
                if let Some(Entry::Restore { reg, old }) = self.stack.pop() {
                    self.regs[reg as usize] = old;
                }
            }
            return Ok(false);
        }
        // It holds, once (a lookaround is atomic): drop the body's choices
        // and the marker, keep its writes' old values for backtracking past
        // it, and go on from where it was entered.
        let mut kept = at;
        for i in at + 1..self.stack.len() {
            if let entry @ Entry::Restore { .. } = self.stack[i] {
                self.stack[kept] = entry;
                kept += 1;
            }
        }
        self.stack.truncate(kept);
        *pc = cont as usize;
        *pos = entered;
        Ok(true)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    use crate::form_rules::pattern::{Built, build};

    fn tree(pattern: &str, allowance: usize) -> Tree {
        let units: Vec<u16> = pattern.encode_utf16().collect();
        match build(&units, allowance) {
            Built::Tree(tree) => tree,
            other => panic!("{pattern:?}: {other:?}"),
        }
    }

    /// Groups looked at, and steps counted, matching `pattern` on `value`.
    fn examined(pattern: &str, value: &str) -> (u64, u64) {
        let program = compile(tree(pattern, usize::MAX)).unwrap();
        let input: Vec<u16> = value.encode_utf16().collect();
        EXAMINED.with(|examined| examined.set(0));
        let (ran, used) = run(&program, &input, u64::MAX, u64::MAX);
        assert_eq!(ran, Ran::Matches, "{pattern:?}");
        (EXAMINED.with(std::cell::Cell::get), used.steps)
    }

    /// Review #478 B1: a reference to a name that many groups bear looked at
    /// every one of them in a single step.
    #[test]
    fn a_reference_to_a_repeated_name_looks_at_one_group_a_step() {
        let value = "x".repeat(1_000);
        for groups in [1usize, 2, 700] {
            let names = vec!["(?<a>)"; groups].join("|");
            let pattern = format!("(?:{names})??(?:\\k<a>x)*$");
            let (examined, steps) = examined(&pattern, &value);
            assert!(
                examined <= steps,
                "{groups} groups named a: {examined} groups looked at in {steps} steps"
            );
        }
    }

    /// Review #478 B1 and F1: what the compiled program holds stays within
    /// what the parser charged the size limit, however many references there
    /// are to a name many groups bear.
    #[test]
    fn the_program_stays_within_what_the_tree_was_charged() {
        let names = vec!["(?<a>x)"; 2_000].join("|");
        let references = "\\k<a>".repeat(2_000);
        for pattern in [
            format!("(?:{names}){references}"),
            format!("(?=){}", "a*".repeat(20_000)),
            format!("(?=){}", "(?:a|b|c)".repeat(5_000)),
            format!("(?=){}", "(a)".repeat(5_000)),
            format!("(?=){}", "(?<=(?!a)b)".repeat(5_000)),
            "^(?=.*[A-Za-z])(?=.*\\d).+$".to_string(),
        ] {
            let tree = tree(&pattern, usize::MAX);
            let charged = tree.bytes;
            let held = compile(tree).unwrap().heap_bytes();
            assert!(
                held <= charged,
                "{}…: the program holds {held} bytes, the tree was charged {charged}",
                &pattern[..20.min(pattern.len())]
            );
        }
    }

    #[test]
    fn an_entry_is_sixteen_bytes_on_64_bit_targets() {
        if cfg!(target_pointer_width = "64") {
            assert_eq!(ENTRY_BYTES, 16);
        }
    }
}
