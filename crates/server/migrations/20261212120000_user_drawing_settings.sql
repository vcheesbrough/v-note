-- Per-user drawing settings (#260): the first user-scoped storage the server
-- has. Until now a user existed only as the `owner_id` on their pages, and
-- their pen preset and new-page paper lived on each Android device.
--
-- Three tables, shaped for what the settings grow into (the "pencil case": a
-- set of configured tools, and more drawing preferences) so that growth is
-- more rows and more columns, never a replacement:
--
--   user_settings          one row per user who has changed a setting: the
--                          scalar preferences, and the revision that orders
--                          every change to any of the user's settings
--   user_tool_presets      the user's configured tools, one row per tool id
--   user_settings_clients  per installation, the highest update applied
--
-- A user with no row has the defaults; nothing is created until they change
-- something.
--
-- Expand-only and compatible with the previous release: three new tables it
-- never touches.
CREATE TABLE IF NOT EXISTS user_settings (
    owner_id TEXT PRIMARY KEY,
    -- Counts the updates applied to this user's settings. Clients keep the
    -- highest they have seen and ignore anything older.
    revision BIGINT NOT NULL DEFAULT 0,
    -- The paper a new page starts with, in the wire vocabulary of
    -- `pages.paper`. Deliberately without that column's CHECK: the server only
    -- stores a value serde accepted, and reads an unknown one as `none`, so a
    -- paper a later release adds does not strand a row an older one reads.
    new_page_paper TEXT NOT NULL DEFAULT 'none',
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- A tool's style is the `StrokeStyle` JSON a stroke carries, kept whole: a
-- later tool kind brings its own parameters without a schema change.
CREATE TABLE IF NOT EXISTS user_tool_presets (
    owner_id TEXT NOT NULL REFERENCES user_settings (owner_id) ON DELETE CASCADE,
    tool_id TEXT NOT NULL,
    style JSONB NOT NULL,
    PRIMARY KEY (owner_id, tool_id)
);

-- What makes an update safe to retry, and keeps an older one from coming
-- back: an update is applied only when its `client_seq` is above the highest
-- already applied for its installation. An installation is a device's install
-- of the app (its id is minted there, and again after a reinstall or cleared
-- app data), and the id is whatever the caller sends, so the rows are bounded
-- by the server rather than by good behaviour: it keeps the installations
-- most recently applied for, by `last_seen_at`, and deletes the rest in the
-- transaction that adds one (`MAX_SETTINGS_CLIENTS`, `routes/settings.rs`).
CREATE TABLE IF NOT EXISTS user_settings_clients (
    owner_id TEXT NOT NULL REFERENCES user_settings (owner_id) ON DELETE CASCADE,
    client_id TEXT NOT NULL,
    last_seq BIGINT NOT NULL,
    -- When an update from this installation was last applied.
    last_seen_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (owner_id, client_id)
);
