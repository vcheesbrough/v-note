//! Protocol version negotiation (#404, agent-shared `api-versioning`).
//!
//! Everything here is **unversioned**: the handshake that reports which
//! protocol versions a server serves, the error an unserved version's routes
//! answer with, and the rule a client selects by. None of it may ever change
//! shape — a client cannot negotiate its way to a new handshake — so nothing
//! else belongs in this module. Whatever more a client needs is an operation
//! of a version.
//!
//! A protocol version is named `v<N>` and owns the routes under `/api/v<N>/`.
//! The crate root is the wire definition of [`crate::PROTOCOL_VERSION`].

use serde::{Deserialize, Serialize};

/// The handshake: `POST` a [`VersionsRequest`], get a [`VersionsResponse`].
/// The one `/api` operation that belongs to no version.
pub const HANDSHAKE_PATH: &str = "/api/versions";

/// Under which every version's routes live: `/api/v9/pages`.
pub const API_ROOT: &str = "/api";

/// HTTP status of the version-not-served error. No operation of any version
/// answers with it, and it is not the transport's not-found, so a retired
/// version never looks like a mistyped route.
pub const VERSION_NOT_SERVED_STATUS: u16 = 426;

/// [`VersionNotServed::error`], always.
pub const VERSION_NOT_SERVED_ERROR: &str = "version_not_served";

/// The longest version name the grammar admits: `v` and nine digits.
const MAX_VERSION_NAME_LEN: usize = 10;

/// What a client sends: every version it can speak, most preferred first.
/// The server keeps it for its usage records and for nothing else — the answer
/// is the same whatever is listed.
#[cfg_attr(feature = "openapi", derive(utoipa::ToSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct VersionsRequest {
    pub versions: Vec<String>,
}

/// One protocol version a server serves.
#[cfg_attr(feature = "openapi", derive(utoipa::ToSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ServedVersion {
    pub version: String,
    /// RFC 3339, UTC. The server does not expect to retire the version before
    /// this date; it is intent, not a guarantee, and absent for a version with
    /// no retirement planned.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub deprecated_at: Option<String>,
}

/// Every version the server serves, most preferred first.
#[cfg_attr(feature = "openapi", derive(utoipa::ToSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct VersionsResponse {
    pub versions: Vec<ServedVersion>,
}

/// Body of the version-not-served error ([`VERSION_NOT_SERVED_STATUS`]): the
/// request named a version this server does not serve — retired, or never
/// served. The request was not executed.
#[cfg_attr(feature = "openapi", derive(utoipa::ToSchema))]
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct VersionNotServed {
    /// [`VERSION_NOT_SERVED_ERROR`].
    pub error: String,
    /// The version the request asked for.
    pub version: String,
}

impl VersionNotServed {
    pub fn new(version: &str) -> Self {
        Self {
            error: VERSION_NOT_SERVED_ERROR.to_string(),
            version: version.to_string(),
        }
    }

    /// Whether a response with this `status` and `body` is the
    /// version-not-served error. Both are checked: the status alone could be
    /// something in between answering, and the body alone is never looked at
    /// on a success.
    pub fn matches(status: u16, body: &[u8]) -> bool {
        status == VERSION_NOT_SERVED_STATUS
            && serde_json::from_slice::<Self>(body)
                .is_ok_and(|parsed| parsed.error == VERSION_NOT_SERVED_ERROR)
    }
}

/// Whether `name` has the shape of a protocol version: `v` and one to nine
/// digits, no leading zero. The bound keeps a name parseable as a `u32` and
/// short enough to echo back or log.
pub fn is_version_name(name: &str) -> bool {
    name.len() <= MAX_VERSION_NAME_LEN
        && name.strip_prefix('v').is_some_and(|digits| {
            !digits.is_empty()
                && !digits.starts_with('0')
                && digits.bytes().all(|byte| byte.is_ascii_digit())
        })
}

/// The route prefix a version owns: `/api/v9`.
pub fn version_root(version: &str) -> String {
    format!("{API_ROOT}/{version}")
}

/// The version a request path names — `v9` for `/api/v9/pages` — or `None` for
/// a path that is not version-shaped: the handshake, a pre-handshake route
/// such as `/api/pages`, or anything outside `/api`.
pub fn route_version(path: &str) -> Option<&str> {
    let segment = path
        .strip_prefix(API_ROOT)?
        .strip_prefix('/')?
        .split('/')
        .next()?;
    is_version_name(segment).then_some(segment)
}

/// `path` without the version it names: `/api/pages` for `/api/v9/pages`. A
/// path that names none is returned as it is.
pub fn unversioned_path(path: &str) -> std::borrow::Cow<'_, str> {
    match route_version(path) {
        // `/api` + `/v9` is a prefix of `path`, so the slice is in bounds and
        // on a character boundary; what is left is `/pages`, or nothing.
        Some(version) => {
            let rest = &path[API_ROOT.len() + 1 + version.len()..];
            std::borrow::Cow::Owned(format!("{API_ROOT}{rest}"))
        }
        None => std::borrow::Cow::Borrowed(path),
    }
}

/// The version a client selects from a server's list (§1.4 of the contract):
/// the server's most preferred version the client speaks, passing over one
/// that carries a deprecation date when the client also speaks one that does
/// not. `None` when they have no version in common.
pub fn select(served: &[ServedVersion], speaks: impl Fn(&str) -> bool) -> Option<&ServedVersion> {
    let mut common = served.iter().filter(|version| speaks(&version.version));
    let first = common.next()?;
    if first.deprecated_at.is_none() {
        return Some(first);
    }
    Some(
        common
            .find(|version| version.deprecated_at.is_none())
            .unwrap_or(first),
    )
}

/// Client and server have no protocol version in common. Names both lists,
/// each most preferred first.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct IncompatibleVersion {
    pub client: Vec<String>,
    pub server: Vec<String>,
}

impl std::fmt::Display for IncompatibleVersion {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(
            f,
            "no protocol version in common: this client speaks {}, the server serves {}",
            list(&self.client),
            list(&self.server)
        )
    }
}

impl std::error::Error for IncompatibleVersion {}

fn list(versions: &[String]) -> String {
    if versions.is_empty() {
        "none".to_string()
    } else {
        versions.join(", ")
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn served(versions: &[(&str, Option<&str>)]) -> Vec<ServedVersion> {
        versions
            .iter()
            .map(|(version, deprecated_at)| ServedVersion {
                version: (*version).to_string(),
                deprecated_at: deprecated_at.map(str::to_string),
            })
            .collect()
    }

    fn selected(versions: &[(&str, Option<&str>)], client: &[&str]) -> Option<String> {
        select(&served(versions), |name| client.contains(&name))
            .map(|version| version.version.clone())
    }

    #[test]
    fn a_version_name_is_v_and_digits() {
        for name in ["v1", "v9", "v10", "v123456789"] {
            assert!(is_version_name(name), "{name}");
        }
        for name in [
            "",
            "v",
            "9",
            "V9",
            "v09",
            "v0",
            "v9a",
            "v-9",
            "v 9",
            "versions",
            "v1234567890",
        ] {
            assert!(!is_version_name(name), "{name}");
        }
    }

    #[test]
    fn a_route_names_the_version_that_owns_it() {
        assert_eq!(route_version("/api/v9/pages"), Some("v9"));
        assert_eq!(route_version("/api/v10"), Some("v10"));
        assert_eq!(route_version("/api/v9/pages/v8/realtime"), Some("v9"));
    }

    #[test]
    fn a_route_outside_every_version_names_none() {
        for path in [
            "/api/versions",
            "/api/pages",
            "/api",
            "/api/",
            "/health",
            "/v9/pages",
            "/apis/v9/pages",
            "/api/v9x/pages",
            "/",
            "",
        ] {
            assert_eq!(route_version(path), None, "{path}");
        }
    }

    #[test]
    fn the_unversioned_path_drops_only_the_version() {
        assert_eq!(unversioned_path("/api/v9/pages/p1"), "/api/pages/p1");
        assert_eq!(unversioned_path("/api/v9"), "/api");
        assert_eq!(unversioned_path("/api/pages"), "/api/pages");
        assert_eq!(unversioned_path("/health"), "/health");
    }

    #[test]
    fn version_root_is_the_prefix_route_version_reads_back() {
        assert_eq!(version_root("v9"), "/api/v9");
        assert_eq!(
            route_version(&format!("{}/meta", version_root("v9"))),
            Some("v9")
        );
    }

    #[test]
    fn selects_the_servers_most_preferred_common_version() {
        let server = [("v11", None), ("v10", None), ("v9", None)];
        assert_eq!(selected(&server, &["v9", "v10"]).as_deref(), Some("v10"));
        // The server's order decides, not the client's.
        assert_eq!(selected(&server, &["v9", "v11"]).as_deref(), Some("v11"));
    }

    #[test]
    fn a_server_newer_than_the_client_still_has_a_version_for_it() {
        let server = [("v12", None), ("v11", None), ("v9", None)];
        assert_eq!(selected(&server, &["v9"]).as_deref(), Some("v9"));
    }

    #[test]
    fn passes_over_a_deprecated_version_when_another_is_spoken() {
        let server = [("v10", Some("2027-01-01T00:00:00Z")), ("v9", None)];
        assert_eq!(selected(&server, &["v10", "v9"]).as_deref(), Some("v9"));
    }

    #[test]
    fn selects_a_deprecated_version_when_it_is_the_only_one_in_common() {
        let server = [("v10", None), ("v9", Some("2027-01-01T00:00:00Z"))];
        let list = served(&server);
        let version = select(&list, |name| name == "v9").expect("v9 is in common");
        assert_eq!(version.version, "v9");
        assert_eq!(
            version.deprecated_at.as_deref(),
            Some("2027-01-01T00:00:00Z")
        );
    }

    #[test]
    fn among_deprecated_versions_the_servers_preference_holds() {
        let server = [
            ("v10", Some("2027-01-01T00:00:00Z")),
            ("v9", Some("2026-06-01T00:00:00Z")),
        ];
        assert_eq!(selected(&server, &["v9", "v10"]).as_deref(), Some("v10"));
    }

    #[test]
    fn nothing_in_common_selects_nothing() {
        assert_eq!(selected(&[("v10", None)], &["v9"]), None);
        assert_eq!(selected(&[], &["v9"]), None);
    }

    #[test]
    fn the_incompatible_version_error_names_both_lists() {
        let error = IncompatibleVersion {
            client: vec!["v9".to_string()],
            server: vec!["v11".to_string(), "v10".to_string()],
        };
        assert_eq!(
            error.to_string(),
            "no protocol version in common: this client speaks v9, the server serves v11, v10"
        );
    }

    #[test]
    fn version_not_served_is_recognised_by_status_and_body_together() {
        let body = serde_json::to_vec(&VersionNotServed::new("v8")).expect("serialises");
        assert!(VersionNotServed::matches(426, &body));
        // Another status carrying the body, and the status without the body,
        // are both something else.
        assert!(!VersionNotServed::matches(404, &body));
        assert!(!VersionNotServed::matches(426, b"upgrade required"));
        assert!(!VersionNotServed::matches(
            426,
            br#"{"error":"other","version":"v8"}"#
        ));
    }
}
