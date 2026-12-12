//! The client half of protocol version negotiation (#404, agent-shared
//! `api-versioning`), free of anything a browser provides so it is tested on
//! the host.
//!
//! - [`ApiVersion`] is every version this build can speak.
//! - A [`Transport`] is bound to one of them and is the only way to an API
//!   URL, so a request cannot travel on a version that was not negotiated.
//! - Each version has a **dialer** module ([`v10`]) holding its routes.
//!   [`Transport::bind`] picks it with an exhaustive `match`: declaring a
//!   version without writing its dialer does not compile, and there is no
//!   fallback to another version's.

use protocol::versioning::{IncompatibleVersion, ServedVersion, select};

/// Every protocol version this build speaks, **most preferred first**.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum ApiVersion {
    V10,
}

impl ApiVersion {
    /// In declaration order, which is preference order.
    pub(crate) const ALL: [Self; 1] = [Self::V10];

    pub(crate) fn name(self) -> &'static str {
        match self {
            Self::V10 => "v10",
        }
    }

    fn named(name: &str) -> Option<Self> {
        Self::ALL.into_iter().find(|version| version.name() == name)
    }

    /// What this build sends in the handshake.
    pub(crate) fn names() -> Vec<String> {
        Self::ALL
            .iter()
            .map(|version| version.name().to_string())
            .collect()
    }
}

/// One version's routes. `{page_id}` is the only placeholder; the templates
/// are also what a request's span is grouped by.
#[derive(Debug, PartialEq, Eq)]
pub(crate) struct Dialer {
    meta: &'static str,
    me: &'static str,
    pages: &'static str,
    page: &'static str,
    realtime_ticket: &'static str,
    realtime: &'static str,
    page_realtime: &'static str,
    telemetry_config: &'static str,
}

/// Protocol 10's dialer.
mod v10 {
    pub(super) const DIALER: super::Dialer = super::Dialer {
        meta: "/api/v10/meta",
        me: "/api/v10/me",
        pages: "/api/v10/pages",
        page: "/api/v10/pages/{page_id}",
        realtime_ticket: "/api/v10/realtime-ticket",
        realtime: "/api/v10/realtime",
        page_realtime: "/api/v10/pages/{page_id}/realtime",
        telemetry_config: "/api/v10/telemetry/config",
    };
}

/// One operation's address: the template its span is named by, and the URL.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct Route {
    pub(crate) template: &'static str,
    pub(crate) url: String,
}

impl Route {
    fn fixed(template: &'static str) -> Self {
        Self {
            template,
            url: template.to_string(),
        }
    }

    fn of_page(template: &'static str, page_id: &str) -> Self {
        Self {
            template,
            url: template.replace("{page_id}", page_id),
        }
    }
}

/// The API as one negotiated version addresses it. Obtainable only by naming
/// the version ([`Transport::bind`]); a re-handshake makes a new one and never
/// rebinds this one.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct Transport {
    version: ApiVersion,
    dialer: &'static Dialer,
}

impl Transport {
    pub(crate) fn bind(version: ApiVersion) -> Self {
        let dialer = match version {
            ApiVersion::V10 => &v10::DIALER,
        };
        Self { version, dialer }
    }

    pub(crate) fn version(&self) -> ApiVersion {
        self.version
    }

    pub(crate) fn meta(&self) -> Route {
        Route::fixed(self.dialer.meta)
    }

    pub(crate) fn me(&self) -> Route {
        Route::fixed(self.dialer.me)
    }

    pub(crate) fn pages(&self) -> Route {
        Route::fixed(self.dialer.pages)
    }

    pub(crate) fn page(&self, page_id: &str) -> Route {
        Route::of_page(self.dialer.page, page_id)
    }

    pub(crate) fn realtime_ticket(&self) -> Route {
        Route::fixed(self.dialer.realtime_ticket)
    }

    pub(crate) fn realtime(&self) -> Route {
        Route::fixed(self.dialer.realtime)
    }

    pub(crate) fn page_realtime(&self, page_id: &str) -> Route {
        Route::of_page(self.dialer.page_realtime, page_id)
    }

    pub(crate) fn telemetry_config(&self) -> Route {
        Route::fixed(self.dialer.telemetry_config)
    }

    /// Every operation's route, for the test that holds each to its version.
    #[cfg(test)]
    fn every_route(&self) -> Vec<Route> {
        vec![
            self.meta(),
            self.me(),
            self.pages(),
            self.page("page_1"),
            self.realtime_ticket(),
            self.realtime(),
            self.page_realtime("page_1"),
            self.telemetry_config(),
        ]
    }
}

/// What a handshake came to.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct Negotiated {
    pub(crate) transport: Transport,
    /// Set when the selected version carries a deprecation date: the page
    /// still works, and says so where its operator will see it.
    pub(crate) deprecated_at: Option<String>,
}

/// Selects from the server's list (§1.4): its most preferred version this
/// build speaks, passing over a deprecated one when another is spoken. A
/// version that is not in the list is never selected.
pub(crate) fn negotiate(served: &[ServedVersion]) -> Result<Negotiated, IncompatibleVersion> {
    select(served, |name| ApiVersion::named(name).is_some())
        .and_then(|selected| {
            ApiVersion::named(&selected.version).map(|version| Negotiated {
                transport: Transport::bind(version),
                deprecated_at: selected.deprecated_at.clone(),
            })
        })
        .ok_or_else(|| IncompatibleVersion {
            client: ApiVersion::names(),
            server: served
                .iter()
                .map(|version| version.version.clone())
                .collect(),
        })
}

/// A server with no handshake predates versions: it serves exactly the one
/// unversioned protocol, which is not one this build speaks.
pub(crate) fn no_handshake() -> IncompatibleVersion {
    IncompatibleVersion {
        client: ApiVersion::names(),
        server: Vec::new(),
    }
}

#[cfg(test)]
mod tests {
    use protocol::versioning::{VersionsResponse, route_version};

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

    /// For **every** declared version: each operation's URL and template are
    /// routes of that version. Iterates the enumeration, so a new version is
    /// held to it without this test being touched.
    #[test]
    fn every_operation_of_every_version_is_on_that_versions_routes() {
        for version in ApiVersion::ALL {
            let transport = Transport::bind(version);
            assert_eq!(transport.version(), version);
            let routes = transport.every_route();
            assert_eq!(routes.len(), 8, "every dialer route is listed");
            for route in routes {
                assert_eq!(
                    route_version(&route.url),
                    Some(version.name()),
                    "{}",
                    route.url
                );
                assert_eq!(
                    route_version(route.template),
                    Some(version.name()),
                    "{}",
                    route.template
                );
                assert!(!route.url.contains('{'), "{} is filled in", route.url);
            }
        }
    }

    #[test]
    fn a_page_route_names_its_page() {
        let transport = Transport::bind(ApiVersion::V10);
        assert_eq!(transport.page("page_1").url, "/api/v10/pages/page_1");
        assert_eq!(
            transport.page("page_1").template,
            "/api/v10/pages/{page_id}"
        );
        assert_eq!(
            transport.page_realtime("page_1").url,
            "/api/v10/pages/page_1/realtime"
        );
    }

    #[test]
    fn version_names_are_distinct_and_well_formed() {
        let names = ApiVersion::names();
        for (index, name) in names.iter().enumerate() {
            assert!(protocol::versioning::is_version_name(name), "{name}");
            assert!(!names[..index].contains(name), "{name} is declared twice");
            assert_eq!(
                ApiVersion::named(name).map(ApiVersion::name),
                Some(name.as_str())
            );
        }
        assert_eq!(ApiVersion::named("v8"), None);
    }

    /// The shared fixture is a server a version ahead of this build that still
    /// serves v10, with a retirement date on it.
    #[test]
    fn a_server_newer_than_this_build_still_connects() {
        let fixture: VersionsResponse =
            serde_json::from_str(include_str!("../../../contracts/fixtures/versions.json"))
                .expect("versions fixture should parse");

        let negotiated = negotiate(&fixture.versions).expect("v10 is in common");

        assert_eq!(negotiated.transport.version(), ApiVersion::V10);
        // Selecting a deprecated version is a warning to raise, never a failure.
        assert_eq!(
            negotiated.deprecated_at.as_deref(),
            Some("2027-06-01T00:00:00Z")
        );
    }

    #[test]
    fn a_version_with_no_retirement_date_negotiates_without_a_warning() {
        let negotiated = negotiate(&served(&[("v10", None)])).expect("v10 is in common");
        assert_eq!(negotiated.transport, Transport::bind(ApiVersion::V10));
        assert_eq!(negotiated.deprecated_at, None);
    }

    #[test]
    fn no_version_in_common_is_the_incompatible_version_error_naming_both_lists() {
        let error =
            negotiate(&served(&[("v12", None), ("v11", None)])).expect_err("nothing is in common");

        assert_eq!(error.client, ["v10"]);
        assert_eq!(error.server, ["v12", "v11"]);
        assert_eq!(
            error.to_string(),
            "no protocol version in common: this client speaks v10, the server serves v12, v11"
        );
    }

    #[test]
    fn a_server_without_a_handshake_serves_nothing_this_build_speaks() {
        let error = no_handshake();
        assert_eq!(error.client, ["v10"]);
        assert!(error.server.is_empty());
    }
}
