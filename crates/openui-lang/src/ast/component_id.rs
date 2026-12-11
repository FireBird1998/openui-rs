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

    /// Recognize the wire form produced by a parsed call without allocating.
    pub(crate) fn parts(text: &str) -> Option<(&str, Option<usize>)> {
        let (name, inline) = match text.split_once('.') {
            Some((name, suffix)) => {
                if suffix.starts_with('0') && suffix.len() != 1 {
                    return None;
                }
                if !suffix.bytes().all(|b| b.is_ascii_digit()) {
                    return None;
                }
                (name, Some(suffix.parse().ok()?))
            }
            None => (text, None),
        };
        let identifier = name.strip_prefix('$').unwrap_or(name);
        let (first, rest) = identifier.as_bytes().split_first()?;
        if !(first.is_ascii_alphabetic() || *first == b'_')
            || !rest.iter().all(|b| b.is_ascii_alphanumeric() || *b == b'_')
        {
            return None;
        }
        Some((name, inline))
    }

    pub(crate) fn len(&self) -> usize {
        self.0.statement.len()
            + self
                .0
                .inline
                .map_or(0, |n| n.checked_ilog10().unwrap_or(0) as usize + 2)
    }

    /// Size of the JSON member, including its leading comma.
    #[doc(hidden)]
    pub fn member_size(&self) -> usize {
        // Statement names are ASCII identifiers (with a possible leading $).
        ",\"componentId\":\"\"".len() + self.len()
    }

    pub(crate) fn to_text(&self) -> String {
        let mut out = String::with_capacity(self.len());
        write!(out, "{self}").expect("writing to a string");
        out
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
