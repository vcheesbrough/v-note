//! Protocol versions (#404, agent-shared `api-versioning`): which versions
//! this server serves, and the three things that are the same for all of them.
//!
//! ```text
//! POST /api/versions ───────────► the served list          (handshake)
//!
//! /api/v9/… ─── v9 shim ────────► routes::*, realtime::*   (shared)
//!
//! /api/v<N>/… not served ───────► 426 version_not_served   (gate)
//! ```
//!
//! - [`handshake`] is unversioned and outside every shim: it reports
//!   [`Served`] and nothing else.
//! - A **shim** ([`v9`]) is one version's routes, built over the one
//!   `AppState` every other version's shim is built over. What a shim knows
//!   that the handlers behind it do not is carried by its [`Mount`].
//! - [`version_gate`] answers every version-shaped route no shim owns.
//!   Retiring a version is deleting its entry in [`served_versions`]: its
//!   routes fall to the gate.
//! - [`openapi`] serves one OpenAPI document per served version, and one for
//!   what is outside every version. Like the handshake it is unversioned: it
//!   describes the versions, it is not an operation of one.
//!
//! The handlers in `routes` and `realtime` are the adapter code every served
//! version shares, and the `protocol` types they pass through are identical
//! in every served version — there is one. `tests/wire_types.rs` holds the
//! list of those types; a version that changes one gets a core type and a
//! translation in each shim.

mod gate;
mod handshake;
pub(crate) mod openapi;
pub(crate) mod v9;

#[cfg(test)]
mod tests;

use axum::Router;
use protocol::versioning::{ServedVersion, VersionsResponse};
use protocol::{LibraryEvent, PageSummary, ThumbnailMetadata};

use crate::AppState;

pub(crate) use gate::version_gate;
pub(crate) use handshake::routes as handshake_routes;

/// One protocol version this server serves.
#[derive(Clone, Copy)]
pub(crate) struct Version {
    /// `v9`: what the handshake lists and the routes are prefixed with.
    pub name: &'static str,
    /// RFC 3339, UTC: when the version is expected to be retired, once that is
    /// planned. Reported by the handshake; nothing here acts on it.
    pub deprecated_at: Option<&'static str>,
    /// Builds the version's routes, relative to `/api/<name>`.
    pub shim: fn(&AppState) -> Router,
    /// The version's OpenAPI document (#165), its paths relative to
    /// `/api/<name>` like the routes they describe.
    pub document: fn() -> utoipa::openapi::OpenApi,
}

/// Every version served, **most preferred first** — the order the handshake
/// reports and clients select by.
pub(crate) fn served_versions() -> Vec<Version> {
    vec![v9::VERSION]
}

/// The served versions as the handshake and the gate read them.
pub(crate) struct Served(Vec<Version>);

impl Served {
    pub(crate) fn new(versions: Vec<Version>) -> Self {
        Self(versions)
    }

    pub(crate) fn iter(&self) -> impl Iterator<Item = &Version> {
        self.0.iter()
    }

    /// The served version `requested` names, as its own `'static` name — the
    /// only form of a client-supplied version that may become a metric label.
    pub(crate) fn name_of(&self, requested: &str) -> Option<&'static str> {
        self.iter()
            .map(|version| version.name)
            .find(|name| *name == requested)
    }

    fn response(&self) -> VersionsResponse {
        VersionsResponse {
            versions: self
                .iter()
                .map(|version| ServedVersion {
                    version: version.name.to_string(),
                    deprecated_at: version.deprecated_at.map(str::to_string),
                })
                .collect(),
        }
    }
}

/// Where a set of routes is mounted, and so what its responses must say about
/// themselves: a shim's own knowledge, handed to the shared handlers as a
/// request extension. It carries no version to branch on — only the two values
/// that differ by address.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct Mount {
    /// The prefix the routes answer under, and the one every URL in a response
    /// is written with: a client follows a thumbnail URL as given, and it must
    /// lead back to the version the client negotiated.
    root: &'static str,
    /// `MetaResponse.protocol_version` for these routes.
    protocol_version: u32,
}

impl Mount {
    /// The routes as they were before versions had their own: `/api/pages`.
    /// Builds that predate the handshake (0.102 and earlier) know no other
    /// address, so v9 answers here too until none of them is left —
    /// `docs/PLAN.md` → Client–server version alignment.
    pub(crate) const PRE_HANDSHAKE: Self = Self {
        root: protocol::versioning::API_ROOT,
        protocol_version: protocol::PROTOCOL_VERSION,
    };

    pub(crate) const fn new(root: &'static str, protocol_version: u32) -> Self {
        Self {
            root,
            protocol_version,
        }
    }

    pub(crate) fn protocol_version(&self) -> u32 {
        self.protocol_version
    }

    pub(crate) fn thumbnail_url(&self, page_id: &str, source_seq: u64) -> String {
        format!("{}/pages/{page_id}/thumbnails/{source_seq}", self.root)
    }

    /// `page` as these routes send it: its thumbnail addressed here.
    pub(crate) fn page(&self, mut page: PageSummary) -> PageSummary {
        self.address(&page.id, &mut page.thumbnail);
        page
    }

    pub(crate) fn pages(&self, pages: Vec<PageSummary>) -> Vec<PageSummary> {
        pages.into_iter().map(|page| self.page(page)).collect()
    }

    /// `event` as a library socket opened on these routes sends it. The hub
    /// fans one event out to sockets of every version, so this runs per
    /// socket, not where the event is published.
    ///
    /// An exhaustive `match`: a new event that carries a page does not compile
    /// until it is addressed.
    pub(crate) fn library_event(&self, event: LibraryEvent) -> LibraryEvent {
        match event {
            LibraryEvent::PageCreated { page } => LibraryEvent::PageCreated {
                page: self.page(page),
            },
            LibraryEvent::PageBinned { page } => LibraryEvent::PageBinned {
                page: self.page(page),
            },
            LibraryEvent::PageRestored { page } => LibraryEvent::PageRestored {
                page: self.page(page),
            },
            LibraryEvent::PageThumbnailUpdated {
                page_id,
                mut thumbnail,
            } => {
                self.address(&page_id, &mut thumbnail);
                LibraryEvent::PageThumbnailUpdated { page_id, thumbnail }
            }
            event @ (LibraryEvent::PageDeleted { .. } | LibraryEvent::PageUpdated { .. }) => event,
        }
    }

    fn address(&self, page_id: &str, thumbnail: &mut ThumbnailMetadata) {
        if let ThumbnailMetadata::Available { source_seq, url } = thumbnail {
            *url = self.thumbnail_url(page_id, *source_seq);
        }
    }
}
