use std::fmt::{self, Write};
use std::sync::Arc;

/// The source name of a component call in a parse result. Inline calls append
/// a dot and a zero-based number to their statement's name.
///
/// Calls in the same statement share its name, so stamping a wide expression
/// under a long name takes space linear in the input.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ComponentId(Arc<Source>);

#[derive(Debug, PartialEq, Eq)]
struct Source {
    statement: Arc<str>,
    inline: Option<usize>,
}

impl ComponentId {
    pub(crate) fn new(statement: Arc<str>, inline: Option<usize>) -> Self {
        Self(Arc::new(Source { statement, inline }))
    }

    pub(crate) fn len(&self) -> usize {
        self.0.statement.len()
            + self
                .0
                .inline
                .map_or(0, |n| n.checked_ilog10().unwrap_or(0) as usize + 2)
    }

    pub(crate) fn member_size(&self) -> usize {
        // Statement names are ASCII identifiers (with a possible leading $).
        ",\"componentId\":\"\"".len() + self.len()
    }

    pub(crate) fn write_member(&self, out: &mut String) {
        write!(out, ",\"componentId\":\"{self}\"").expect("writing to a string");
    }
}

impl fmt::Display for ComponentId {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.0.statement)?;
        if let Some(n) = self.0.inline {
            write!(f, ".{n}")?;
        }
        Ok(())
    }
}
