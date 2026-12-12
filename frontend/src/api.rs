//! HTTP calls and WebSocket URLs. Every request carries a request id the
//! server echoes, so a browser failure can be matched to a server log line, and
//! a `traceparent` (#354) so the server's span becomes a child of the browser's.
//!
//! The two are not redundant: `X-Request-Id` is what appears in a log line a
//! human greps for, `traceparent` is what a backend joins on. Neither replaced
//! the other.

use std::cell::{Cell, RefCell};
use std::panic::Location;

use futures_util::FutureExt;
use futures_util::future::{LocalBoxFuture, Shared};
use gloo_net::http::{Request, RequestBuilder, Response};
use js_sys::Date;
use leptos::prelude::*;
use protocol::versioning::{
    HANDSHAKE_PATH, IncompatibleVersion, VERSION_NOT_SERVED_STATUS, VersionNotServed,
    VersionsRequest, VersionsResponse,
};
use protocol::{
    ListPagesResponse, MeResponse, MetaResponse, PageSummary, REQUEST_ID_HEADER,
    RealtimeTicketResponse,
};

use crate::sync::{ChannelError, parse_error};
use crate::telemetry::{self, Parent, SpanHandle};

mod version;

use version::{ApiVersion, Route, Transport};

const TRACEPARENT_HEADER: &str = "traceparent";

fn request_id() -> String {
    let now = Date::now().round() as u64;
    let random = (js_sys::Math::random() * 1_000_000_000_000.0).round() as u64;
    format!("spa_{now:x}_{random:x}")
}

/// Opens the client span for one REST call and builds the request inside it, so
/// the `traceparent` names that span and the server's work nests under it.
///
/// `route` is the *template*, never the concrete path: a span attribute with an
/// id in it is fine, but this one is also how spans are grouped, and
/// `/api/v10/pages/abc123` as a name makes every page its own operation.
///
/// `location` is the request function that asked (#453), handed down by
/// [`call`], so the span is not located at the one line every `http.client`
/// span would otherwise share.
fn start(
    location: &'static Location<'static>,
    parent: Parent,
    method: &'static str,
    route: &'static str,
    url: &str,
) -> (RequestBuilder, SpanHandle) {
    let span = telemetry::client_span_at("http.client", parent, location)
        .attr("http.request.method", method)
        .attr("url.template", route);
    let request = match method {
        "GET" => Request::get(url),
        "POST" => Request::post(url),
        "DELETE" => Request::delete(url),
        // No other verb is used here; treating an unknown one as GET would hide
        // the mistake, and the SPA is read-only so there is nothing to add.
        other => unreachable!("unsupported method {other}"),
    }
    .header(REQUEST_ID_HEADER, &request_id())
    .header(TRACEPARENT_HEADER, &span.traceparent());
    (request, span)
}

/// Builds and sends. `RequestBuilder::build` fails only on a malformed header
/// value, which cannot happen for the two this file sets — but it is a `Result`,
/// so it is reported as the request failure it would be rather than unwrapped.
async fn send(request: RequestBuilder) -> Result<Response, gloo_net::Error> {
    request.build()?.send().await
}

/// A response body that did not parse, described without quoting it.
fn response_parse_error(context: &str, error: &gloo_net::Error) -> ChannelError {
    match error {
        gloo_net::Error::SerdeError(error) => parse_error(context, error),
        _ => ChannelError::Server(format!("{context} could not be read")),
    }
}

// ---- Protocol version negotiation (#404) ----------------------------------
//
// Every operation travels on the routes of one negotiated protocol version.
// The handshake (`POST /api/versions`) is the first call this page makes and
// the only one that names no version; what it selects is kept for the life of
// the page, or until the server stops serving it. `version` holds the rules;
// this is the part that talks to the server.

thread_local! {
    /// The negotiated transport. Nothing rebinds it: a re-handshake replaces it.
    static NEGOTIATED: Cell<Option<Transport>> = const { Cell::new(None) };
    /// The handshake in flight, if any: see [`negotiate`].
    static HANDSHAKING: RefCell<Option<InFlightHandshake>> = const { RefCell::new(None) };
    /// Where [`report_incompatible`] puts what the page shows.
    static INCOMPATIBLE: Cell<Option<RwSignal<Option<String>>>> = const { Cell::new(None) };
}

/// Why there is no version to make a call on.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) enum ConnectError {
    /// The handshake got no usable answer. Worth retrying.
    Unreachable(String),
    /// Server and page have no protocol version in common, or the server
    /// refused the version it had just offered. Retrying cannot fix it; a
    /// reload fetches a page built for this server.
    Incompatible(String),
}

impl ConnectError {
    pub(crate) fn detail(&self) -> &str {
        match self {
            Self::Unreachable(detail) | Self::Incompatible(detail) => detail,
        }
    }
}

/// Names the signal the page shows an incompatible version through. Set once,
/// by `App`.
pub(crate) fn show_incompatible_in(signal: RwSignal<Option<String>>) {
    INCOMPATIBLE.set(Some(signal));
}

fn report_incompatible(detail: &str) {
    if let Some(signal) = INCOMPATIBLE.get() {
        signal.set(Some(detail.to_string()));
    }
}

fn incompatible(parent: Parent, error: &IncompatibleVersion) -> ConnectError {
    let detail = error.to_string();
    telemetry::error_in(parent, detail.clone());
    report_incompatible(&detail);
    ConnectError::Incompatible(detail)
}

/// The handshake: sends what this build speaks, selects from what the server
/// serves. Never cached on failure, so the next call asks again.
async fn handshake(parent: Parent) -> Result<Transport, ConnectError> {
    let (request, span) = start(
        Location::caller(),
        parent,
        "POST",
        HANDSHAKE_PATH,
        HANDSHAKE_PATH,
    );
    let ctx = span.context();
    let request = request.json(&VersionsRequest {
        versions: ApiVersion::names(),
    });
    let sent = match request {
        Ok(request) => request.send().await,
        Err(error) => Err(error),
    };
    let response = match sent {
        Ok(response) => response,
        Err(error) => {
            let message = format!("version handshake failed: {error}");
            span.fail(message.clone());
            return Err(ConnectError::Unreachable(message));
        }
    };
    let status = response.status();
    let span = span.attr("http.response.status_code", status);
    // A server from before the handshake has no such route: its static
    // fallback answers only GET (405), or there is none (404).
    if status == 404 || status == 405 {
        span.fail("the server has no version handshake");
        return Err(incompatible(ctx, &version::no_handshake()));
    }
    if !response.ok() {
        let message = format!("version handshake failed: HTTP {status}");
        span.fail(message.clone());
        return Err(ConnectError::Unreachable(message));
    }
    let served = match response.json::<VersionsResponse>().await {
        Ok(served) => served,
        Err(_) => {
            let message = "version handshake response did not parse".to_string();
            span.fail(message.clone());
            return Err(ConnectError::Unreachable(message));
        }
    };
    match version::negotiate(&served.versions) {
        Ok(negotiated) => {
            let name = negotiated.transport.version().name();
            span.attr("sovereign_notes.api_version", name).end();
            if let Some(deprecated_at) = negotiated.deprecated_at {
                // The page works; whoever runs it should know it will not for
                // ever. The console is where the operator of a web page looks.
                telemetry::warn_in(
                    ctx,
                    format!(
                        "protocol {name} is deprecated: the server may stop serving it after {deprecated_at}"
                    ),
                );
            }
            Ok(negotiated.transport)
        }
        Err(error) => {
            span.fail(error.to_string());
            Err(incompatible(ctx, &error))
        }
    }
}

type InFlightHandshake = Shared<LocalBoxFuture<'static, Result<Transport, ConnectError>>>;

/// Handshakes and keeps what was selected. A page starts several calls at
/// once; the ones that find a handshake in flight wait for its answer rather
/// than each asking, so one page load is one handshake.
async fn negotiate(parent: Parent) -> Result<Transport, ConnectError> {
    let in_flight = HANDSHAKING.with_borrow_mut(|slot| {
        slot.get_or_insert_with(|| {
            async move {
                let result = handshake(parent).await;
                HANDSHAKING.with_borrow_mut(|slot| *slot = None);
                if let Ok(negotiated) = &result {
                    NEGOTIATED.set(Some(*negotiated));
                }
                result
            }
            .boxed_local()
            .shared()
        })
        .clone()
    });
    in_flight.await
}

/// The transport every call is made on, negotiating it first if this is the
/// page's first call.
async fn transport(parent: Parent) -> Result<Transport, ConnectError> {
    match NEGOTIATED.get() {
        Some(negotiated) => Ok(negotiated),
        None => negotiate(parent).await,
    }
}

/// The server answered a call on `refused` with version-not-served: handshake
/// again and select again (§1.6). The refused call was not executed, so the
/// caller repeats it on what this returns — once.
async fn renegotiate(parent: Parent, refused: Transport) -> Result<Transport, ConnectError> {
    // A call that ran alongside may already have negotiated something else.
    if let Some(current) = NEGOTIATED.get()
        && current != refused
    {
        return Ok(current);
    }
    NEGOTIATED.set(None);
    let negotiated = negotiate(parent).await?;
    telemetry::warn_in(
        parent,
        format!(
            "the server stopped serving protocol {}; now using {}",
            refused.version().name(),
            negotiated.version().name()
        ),
    );
    Ok(negotiated)
}

/// The retry on a renegotiated version was refused too: nothing this page can
/// select works.
fn refused_twice(parent: Parent, refused: Transport) -> ConnectError {
    let detail = format!(
        "the server lists protocol {} but does not serve it",
        refused.version().name()
    );
    telemetry::error_in(parent, detail.clone());
    report_incompatible(&detail);
    NEGOTIATED.set(None);
    ConnectError::Incompatible(detail)
}

/// Whether `response` is the version-not-served error. Reads the body, which
/// no caller wants from a `426`.
async fn version_not_served(response: &Response) -> bool {
    response.status() == VERSION_NOT_SERVED_STATUS
        && match response.binary().await {
            Ok(body) => VersionNotServed::matches(VERSION_NOT_SERVED_STATUS, &body),
            Err(_) => false,
        }
}

/// A call that got no response to read.
pub(crate) struct CallFailure {
    /// Statuses and our own words; never content.
    pub(crate) message: String,
    /// The span the failure belongs to, for a log line about it.
    pub(crate) context: Parent,
    /// Retrying cannot help ([`ConnectError::Incompatible`]).
    pub(crate) incompatible: bool,
}

impl CallFailure {
    fn connecting(error: ConnectError, context: Parent) -> Self {
        Self {
            incompatible: matches!(error, ConnectError::Incompatible(_)),
            message: error.detail().to_string(),
            context,
        }
    }

    /// As the channel error a realtime loop acts on.
    fn channel_error(&self, context: &str) -> ChannelError {
        let detail = format!("{context} failed: {}", self.message);
        if self.incompatible {
            ChannelError::Incompatible(detail)
        } else {
            ChannelError::Transport(detail)
        }
    }
}

/// A response, the span its request was made in (status already recorded), and
/// the transport it travelled on.
pub(crate) struct Answer {
    pub(crate) response: Response,
    pub(crate) span: SpanHandle,
    pub(crate) transport: Transport,
}

/// One operation on the negotiated version's routes. `route` picks it from the
/// transport, so the URL can only be one of that version's.
///
/// If the server answers version-not-served, this handshakes again and repeats
/// the call on the newly selected version, once (§1.6).
///
/// Not an `async fn`: `#[track_caller]` has to be read before the future
/// exists for the span to be located at the request function (#453).
#[track_caller]
fn call(
    parent: Parent,
    method: &'static str,
    route: impl Fn(&Transport) -> Route,
) -> impl Future<Output = Result<Answer, CallFailure>> {
    let location = Location::caller();
    async move {
        let mut transport = transport(parent)
            .await
            .map_err(|error| CallFailure::connecting(error, parent))?;
        let mut renegotiated = false;
        loop {
            let route = route(&transport);
            let (request, span) = start(location, parent, method, route.template, &route.url);
            let context = span.context();
            let response = match send(request).await {
                Ok(response) => response,
                Err(error) => {
                    let message = format!("request failed: {error}");
                    span.fail(message.clone());
                    return Err(CallFailure {
                        message,
                        context,
                        incompatible: false,
                    });
                }
            };
            let span = span.attr("http.response.status_code", response.status());
            if !version_not_served(&response).await {
                return Ok(Answer {
                    response,
                    span,
                    transport,
                });
            }
            span.fail("protocol version not served");
            if renegotiated {
                return Err(CallFailure::connecting(
                    refused_twice(context, transport),
                    context,
                ));
            }
            transport = renegotiate(context, transport)
                .await
                .map_err(|error| CallFailure::connecting(error, context))?;
            renegotiated = true;
        }
    }
}

/// `GET /telemetry/config` of the negotiated version, with no span: this is
/// telemetry finding out whether it may run. `None` when there was no answer.
pub(crate) async fn fetch_telemetry_config() -> Option<Response> {
    let parent = telemetry::screen();
    let mut transport = transport(parent).await.ok()?;
    let mut renegotiated = false;
    loop {
        let url = transport.telemetry_config().url;
        let response = Request::get(&url).send().await.ok()?;
        if !version_not_served(&response).await {
            return Some(response);
        }
        if renegotiated {
            refused_twice(parent, transport);
            return None;
        }
        transport = renegotiate(parent, transport).await.ok()?;
        renegotiated = true;
    }
}

/// A realtime ticket and the transport it was issued on: the socket it opens
/// is dialled on the same version.
pub(crate) struct Ticket {
    ticket: String,
    transport: Transport,
}

/// `POST /realtime-ticket`: the short-lived credential both WebSocket
/// channels present, since a browser socket cannot carry a bearer header.
/// `context` names the caller in the error, as before the two copies merged.
///
/// The span matters more here than anywhere else in this file: a browser cannot
/// put a `traceparent` on a WebSocket upgrade, so the server stores *this*
/// request's trace with the ticket and parents the connection to it (#354).
///
/// It is also where a realtime channel learns its version is gone: a browser
/// cannot read a refused upgrade's status, but every connection starts here.
pub(crate) async fn realtime_ticket(parent: Parent, context: &str) -> Result<Ticket, ChannelError> {
    let Answer {
        response,
        span,
        transport,
    } = match call(parent, "POST", Transport::realtime_ticket).await {
        Ok(answer) => answer,
        Err(failure) => {
            telemetry::warn_in(
                failure.context,
                format!("realtime ticket request failed ({context})"),
            );
            return Err(failure.channel_error(context));
        }
    };
    let ctx = span.context();
    if !response.ok() {
        let error = ChannelError::from_status(context, response.status());
        span.fail(error.detail().to_string());
        telemetry::warn_in(
            ctx,
            format!(
                "realtime ticket refused ({context}): HTTP {}",
                response.status()
            ),
        );
        return Err(error);
    }
    match response.json::<RealtimeTicketResponse>().await {
        Ok(ticket) => {
            span.end();
            Ok(Ticket {
                ticket: ticket.ticket,
                transport,
            })
        }
        Err(error) => {
            let error = response_parse_error(context, &error);
            span.fail(error.detail().to_string());
            telemetry::error_in(
                ctx,
                format!("realtime ticket response did not parse ({context})"),
            );
            Err(error)
        }
    }
}

/// `GET /meta`.
pub(crate) async fn fetch_meta(parent: Parent) -> Result<MetaResponse, String> {
    let Answer { response, span, .. } = call(parent, "GET", Transport::meta)
        .await
        .map_err(|failure| failure.message)?;
    let ctx = span.context();
    match response.json::<MetaResponse>().await {
        Ok(meta) => {
            span.end();
            Ok(meta)
        }
        Err(error) => {
            let message = format!("invalid response JSON: {error}");
            span.fail(message.clone());
            telemetry::warn_in(ctx, "meta response did not parse");
            Err(message)
        }
    }
}

/// `GET /me`. `Err(status)` for a non-2xx reply, `Err(0)` for a call that got
/// no reply, `Err(500)` for a profile that does not parse.
pub(crate) async fn fetch_me(parent: Parent) -> Result<MeResponse, u16> {
    let Answer { response, span, .. } = match call(parent, "GET", Transport::me).await {
        Ok(answer) => answer,
        Err(failure) => {
            telemetry::warn_in(failure.context, "profile request failed");
            return Err(0);
        }
    };
    let ctx = span.context();
    if response.ok() {
        return match response.json::<MeResponse>().await {
            Ok(me) => {
                span.end();
                Ok(me)
            }
            Err(_) => {
                span.fail("profile did not parse");
                telemetry::error_in(ctx, "profile response did not parse");
                Err(500)
            }
        };
    }
    // 401/403 here is a signed-out browser, which is a normal state and not
    // a failure: `main` reads it to decide which screen to show.
    span.end();
    Err(response.status())
}

/// `GET /pages`. `pages_loaded` records that the library has answered at
/// all, which is what tells an id that is not in `pages` apart from one the
/// list has simply not reached yet. It lives here rather than at a call site
/// because every successful load establishes it, including the retrying one.
pub(crate) async fn load_pages(
    parent: Parent,
    pages: RwSignal<Vec<PageSummary>>,
    pages_loaded: RwSignal<bool>,
) -> Result<(), ChannelError> {
    let Answer { response, span, .. } = match call(parent, "GET", Transport::pages).await {
        Ok(answer) => answer,
        Err(failure) => {
            telemetry::warn_in(failure.context, "loading pages failed: no response");
            return Err(failure.channel_error("loading pages"));
        }
    };
    let ctx = span.context();
    if !response.ok() {
        let error = ChannelError::from_status("loading pages", response.status());
        span.fail(error.detail().to_string());
        telemetry::error_in(
            ctx,
            format!("loading pages failed: HTTP {}", response.status()),
        );
        return Err(error);
    }
    let body = match response.json::<ListPagesResponse>().await {
        Ok(body) => body,
        Err(error) => {
            // The list carries page titles, so serde's message stays out.
            let error = response_parse_error("pages response", &error);
            span.fail(error.detail().to_string());
            telemetry::error_in(ctx, "pages response did not parse");
            return Err(error);
        }
    };
    // A count, not the pages: titles are the user's content.
    span.attr("sovereign_notes.page_count", body.pages.len() as i64)
        .end();
    pages.set(body.pages);
    pages_loaded.set(true);
    Ok(())
}

/// `DELETE /pages/{id}`. The caller drops the page from the library; see
/// `library::remove_page`.
pub(crate) async fn delete_page(parent: Parent, page_id: &str) -> Result<(), String> {
    let Answer { response, span, .. } =
        match call(parent, "DELETE", |transport| transport.page(page_id)).await {
            Ok(answer) => answer,
            Err(failure) => {
                telemetry::warn_in(failure.context, "deleting page failed: no response");
                return Err(format!("deleting page failed: {}", failure.message));
            }
        };
    let ctx = span.context();
    // The page id is an opaque identifier, not user content, and it is the one
    // thing that makes this span answerable ("which delete failed?").
    let span = span.attr("sovereign_notes.page_id", page_id.to_string());
    if !response.ok() {
        let message = format!("deleting page failed: HTTP {}", response.status());
        span.fail(message.clone());
        telemetry::error_in(
            ctx,
            format!("deleting page failed: HTTP {}", response.status()),
        );
        return Err(message);
    }
    span.end();
    telemetry::info_in(ctx, "page deleted");
    Ok(())
}

/// The library socket's URL, on the version `ticket` was issued by.
pub(crate) fn realtime_url(ticket: &Ticket) -> Result<String, ChannelError> {
    ticket_url(ticket, &ticket.transport.realtime())
}

/// A page socket's URL, on the version `ticket` was issued by.
pub(crate) fn page_realtime_url(page_id: &str, ticket: &Ticket) -> Result<String, ChannelError> {
    ticket_url(ticket, &ticket.transport.page_realtime(page_id))
}

fn ticket_url(ticket: &Ticket, route: &Route) -> Result<String, ChannelError> {
    websocket_url(&format!("{}?ticket={}", route.url, ticket.ticket))
        .map_err(ChannelError::Transport)
}

fn websocket_url(path_and_query: &str) -> Result<String, String> {
    let window = web_sys::window().ok_or_else(|| "window unavailable".to_string())?;
    let location = window.location();
    let protocol = location
        .protocol()
        .map_err(|_| "location protocol unavailable".to_string())?;
    let host = location
        .host()
        .map_err(|_| "location host unavailable".to_string())?;
    let scheme = if protocol == "https:" { "wss" } else { "ws" };
    Ok(format!("{scheme}://{host}{path_and_query}"))
}
