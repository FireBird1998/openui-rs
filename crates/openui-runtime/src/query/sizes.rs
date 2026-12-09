//! Snapshot admission measures each projected body once (#284).
//!
//! Every delivery checks that all the result and error bodies the snapshot
//! projects fit the result size limit together. Walking every held body on
//! each delivery made a small completion cost in proportion to all the
//! result data held. A body is immutable behind its `Arc`, so its exact
//! measured size is remembered against that allocation and reused while it
//! is projected; only bodies new to the snapshot are walked. Every body's
//! visit still costs one unit of the delivery's work, charged before it.
//!
//! The memo is a plain value of the manager. An admission returns the memo
//! for the bodies it admitted, and only a command that commits stores it,
//! so a refused command leaves the memo, and the work of every later
//! command, exactly as they were (#284 reviews). It holds weak references: a
//! remembered allocation cannot be reused by another body while it is
//! remembered, and it keeps no data alive.
use super::*;

/// A body the snapshot projects at one query.
#[derive(Clone, Copy)]
pub(super) enum Projected<'a> {
    /// A cached result or a default, shared behind its `Arc`.
    Shared(&'a Arc<Value>),
    /// An error row, held inline.
    Inline(&'a Value),
}

impl Projected<'_> {
    fn value(&self) -> &Value {
        match self {
            Self::Shared(value) => value,
            Self::Inline(value) => value,
        }
    }

    // The allocation that identifies this body, if it has one.
    fn identity(&self) -> Option<(usize, Body)> {
        match self {
            Self::Shared(value) => Some((
                Arc::as_ptr(value) as *const () as usize,
                Body::Value(Arc::downgrade(value)),
            )),
            Self::Inline(Value::Obj(object)) => Some((
                Arc::as_ptr(object) as *const () as usize,
                Body::Obj(Arc::downgrade(object)),
            )),
            Self::Inline(Value::Arr(items)) => Some((
                Arc::as_ptr(items) as *const () as usize,
                Body::Arr(Arc::downgrade(items)),
            )),
            Self::Inline(_) => None,
        }
    }
}

#[derive(Clone)]
enum Body {
    Value(Weak<Value>),
    Obj(Weak<JsObject<Value>>),
    Arr(Weak<Vec<Value>>),
}

impl Body {
    // The same live allocation. A weak reference keeps its allocation, so
    // an equal address of the same kind is the same body.
    fn same(&self, other: &Body) -> bool {
        match (self, other) {
            (Self::Value(a), Self::Value(b)) => Weak::ptr_eq(a, b) && a.strong_count() != 0,
            (Self::Obj(a), Self::Obj(b)) => Weak::ptr_eq(a, b) && a.strong_count() != 0,
            (Self::Arr(a), Self::Arr(b)) => Weak::ptr_eq(a, b) && a.strong_count() != 0,
            _ => false,
        }
    }
}

/// Exact serialized sizes of the bodies the last committed admission
/// projected, by allocation. Cloning shares it.
#[derive(Clone, Default)]
pub(super) struct BodySizes(Arc<Remembered>);

#[cfg(test)]
impl BodySizes {
    /// The same memo, not an equal one.
    pub(super) fn same(&self, other: &Self) -> bool {
        Arc::ptr_eq(&self.0, &other.0)
    }

    pub(super) fn len(&self) -> usize {
        self.0.sizes.len()
    }
}

// The sizes and the depth limit they were measured under.
#[derive(Default)]
struct Remembered {
    depth: usize,
    sizes: HashMap<usize, (Body, usize)>,
}

/// Admit `bodies` together within the result size limit, on what `work`
/// has left. With `known`, a body it remembers spends its remembered bytes
/// of room and the one unit of its visit, and every visit is charged before
/// any runs; without it every body is measured, as before #284. Returns the
/// memo of this admission's bodies, `None` when the optional memory
/// allowance is on (it reserves room per measurement, so that mode measures
/// every body each time).
pub(super) fn admit(
    bodies: &[Projected<'_>],
    known: Option<&BodySizes>,
    limits: Limits,
    work: &mut work::Allowance,
) -> Result<Option<BodySizes>, QueryCommandError> {
    let memoize = limits.peak_memory().is_none();
    let known = known
        .filter(|_| memoize)
        .map(|known| &known.0)
        .filter(|known| known.depth == limits.depth());
    if known.is_some() {
        // Every body is visited below: its identity probed and remembered.
        work.retirement_walk("body visits", limits, bodies.len())?;
        #[cfg(test)]
        walk_tests::walking("body visits", bodies.len());
    }
    let mut room = limits.result_size();
    let mut next = HashMap::with_capacity(if memoize { bodies.len() } else { 0 });
    let mut misses = Vec::new();
    for body in bodies {
        let identity = body.identity().filter(|_| memoize);
        let remembered = identity.as_ref().and_then(|(address, id)| {
            let (held, bytes) = next.get(address).or_else(|| known?.sizes.get(address))?;
            held.same(id).then_some(*bytes)
        });
        match remembered {
            Some(bytes) if known.is_some() => {
                room = room
                    .checked_sub(bytes)
                    .ok_or(QueryCommandError::Limit(crate::admission::size_error()))?;
                if let Some((address, id)) = identity {
                    next.insert(address, (id, bytes));
                }
            }
            _ => misses.push((*body, identity)),
        }
    }
    if !misses.is_empty() {
        let (measured, flags) = work.phase(limits.with_result_size(room), |eval| {
            let mut sizes = Vec::with_capacity(misses.len());
            for (body, _) in &misses {
                sizes.push(eval.reserve_value_size(body.value())?);
            }
            Some(sizes)
        });
        check_cuts(flags)?;
        let measured = measured.ok_or(QueryCommandError::Limit(crate::admission::size_error()))?;
        for ((_, identity), bytes) in misses.into_iter().zip(measured) {
            if let Some((address, id)) = identity {
                next.insert(address, (id, bytes));
            }
        }
    }
    Ok(memoize.then(|| {
        BodySizes(Arc::new(Remembered {
            depth: limits.depth(),
            sizes: next,
        }))
    }))
}
