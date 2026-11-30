//! Snapshot admission measures each projected body once (#284).
//!
//! Every delivery checks that all the result and error bodies the snapshot
//! projects fit the result size limit together. Walking every held body on
//! each delivery made a small completion cost in proportion to all the
//! result data held. A body is immutable behind its `Arc`, so its exact
//! measured size is remembered against that allocation and reused while it
//! is projected; only bodies new to the snapshot are walked. Every body's
//! visit still costs one unit of the delivery's work, charged before it.
//! The memo holds weak references: a remembered allocation cannot be reused
//! by another body while it is remembered, and it keeps no data alive.
use super::*;
use std::sync::Mutex;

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

/// Exact serialized sizes of the bodies the last admission projected, by
/// allocation. Each manager owns its memo. A candidate starts from a shared
/// copy of its manager's memo and its admissions replace only its own, so a
/// refused candidate leaves the manager's memo, and so the work of every
/// later command, exactly as it was. Committing a candidate commits its memo.
#[derive(Default)]
pub(super) struct BodySizes(Mutex<Arc<Remembered>>);

// The sizes and the depth limit they were measured under.
#[derive(Default)]
struct Remembered {
    depth: usize,
    sizes: HashMap<usize, (Body, usize)>,
}

impl BodySizes {
    /// A candidate's memo: it starts from this one, shared, and is never
    /// written back to it. A poisoned or contended memo starts it empty,
    /// which only means measuring every body again.
    pub(super) fn fork(&self) -> Self {
        let known = self.0.try_lock().map(|known| Arc::clone(&known));
        Self(Mutex::new(known.unwrap_or_default()))
    }

    /// Admit `bodies` together within the result size limit. A remembered
    /// body spends its remembered bytes of room and one unit; every other
    /// body is measured on what `work` has left, as before. The memo is
    /// replaced by this admission's bodies only when it succeeds.
    pub(super) fn admit(
        &self,
        bodies: &[Projected<'_>],
        limits: Limits,
        work: &mut work::Allowance,
    ) -> Result<(), QueryCommandError> {
        // Every body is visited below: its identity probed and remembered.
        // Charge those visits first, so the delivery's balance can stop
        // them before they run (#284 review).
        let (charged, flags) = work.phase(limits, |eval| eval.charge_work(bodies.len()));
        check_cuts(flags)?;
        if !charged {
            return Err(QueryCommandError::Limit(crate::admission::size_error()));
        }
        // The optional memory allowance reserves room per measurement, so
        // that mode keeps measuring every body. A poisoned or contended
        // memo is ignored the same way. The lock is not held while measuring.
        let memoize = limits.peak_memory().is_none();
        let known = if memoize {
            self.0.try_lock().ok().map(|known| Arc::clone(&known))
        } else {
            None
        };
        let mut room = limits.result_size();
        let mut next = HashMap::with_capacity(bodies.len());
        let mut misses = Vec::new();
        for body in bodies {
            let identity = body.identity();
            let remembered = identity.as_ref().and_then(|(address, id)| {
                let (held, bytes) = next.get(address).or_else(|| {
                    let known = known.as_ref().filter(|k| k.depth == limits.depth())?;
                    known.sizes.get(address)
                })?;
                held.same(id).then_some(*bytes)
            });
            match remembered {
                Some(bytes) => {
                    room = room
                        .checked_sub(bytes)
                        .ok_or(QueryCommandError::Limit(crate::admission::size_error()))?;
                    if let Some((address, id)) = identity {
                        next.insert(address, (id, bytes));
                    }
                }
                None => misses.push((*body, identity)),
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
            let measured =
                measured.ok_or(QueryCommandError::Limit(crate::admission::size_error()))?;
            for ((_, identity), bytes) in misses.into_iter().zip(measured) {
                if let Some((address, id)) = identity {
                    next.insert(address, (id, bytes));
                }
            }
        }
        if memoize && let Ok(mut known) = self.0.try_lock() {
            *known = Arc::new(Remembered {
                depth: limits.depth(),
                sizes: next,
            });
        }
        Ok(())
    }
}
