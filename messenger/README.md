# Messenger

Messenger is a standalone Java 17 Spring Boot app. Create a PostgreSQL login role for Messenger and an empty database owned by that role. With a local PostgreSQL server and an existing `messenger` role, run `createdb --username=postgres --template=template0 --owner=messenger messenger`. Set the website and database connection details, then build and run from the repository root. Flyway creates the schema on first startup and applies pending migrations on later starts.

```sh
export MESSENGER_WEBSITE_URL=http://127.0.0.1:8000
export MESSENGER_DB_URL=jdbc:postgresql://127.0.0.1:5432/messenger
export MESSENGER_DB_USER=messenger
export MESSENGER_DB_PASSWORD='your database password'
./mvnw -f messenger/pom.xml package -DskipTests
java -jar messenger/target/messenger-0.1.0-SNAPSHOT.jar
```

On Windows, use `mvnw.cmd` and set the same environment variables in PowerShell. The service binds to `127.0.0.1:8081` by default. Set `MESSENGER_BIND_ADDRESS` or `MESSENGER_PORT` to override it. On the website origin, proxy `/messenger/`, `/api/messenger/`, and `/ws/messenger` to Messenger. Route the website entry point and `/api/auth/` to the website. Messenger itself redirects `/messenger` to `/messenger/`.

Keep subsequent migrations in `src/main/resources/db/migration` with increasing versions. A profile row is created on the first edit. Reference accounts by the website's opaque, URL-safe `user_id`, including users with no Messenger profile row. The website generates hexadecimal IDs. Messenger accepts IDs of 1 to 256 ASCII letters, digits, underscores or hyphens.

## Browser and API

`/messenger/` serves the profile sidebar. The sidebar tabs show the message and contact lists below `#messenger-profile`. The sibling `#messenger-pane` starts empty. The page clears private profile state when hidden or navigated away from and rechecks the session when shown, focused, or kept visible for 30 seconds.

Every protected request uses an HTTP GET to `${MESSENGER_WEBSITE_URL}/api/auth/session`. Messenger forwards the website session cookie (`introduceai_session` by default, configurable with `MESSENGER_WEBSITE_COOKIE`). It requires `authenticated: true`, a valid `user_id`, a nonempty `username`, and a future numeric `expires_at` in Unix seconds. Absent, revoked, and expired sessions return `401`. Upstream failures, timeouts, and invalid session responses return `503`. Handler methods read the verified identity with `@RequestAttribute(WebsiteSession.REQUEST_ATTRIBUTE) WebsiteSession session`.

| Method | Path | Contract |
| --- | --- | --- |
| GET | `/api/messenger/profile` | Returns `user_id`, `username`, `nickname`, `signature`, and nullable `avatar_url`. Until edited, the nickname is the website username and the signature is empty. |
| PUT | `/api/messenger/profile` | JSON with both `nickname` (1–64 characters) and `signature` (0–160 characters). Returns the updated profile. |
| GET | `/api/messenger/profile/avatar` | Returns the current account's PNG avatar, or `404` if none is set. |
| PUT | `/api/messenger/profile/avatar` | Raw PNG or JPEG with its image content type. Up to 2 MiB and 2048 pixels per edge. The server stores a normalized PNG with a maximum edge of 512 pixels and returns the updated profile. |
| POST | `/api/messenger/friend-requests` | JSON with target `user_id`. Returns the pair’s pending application. Java checks the target ID and obtains its name from the authenticated website directory. |
| GET | `/api/messenger/friend-requests` | Returns `incoming` and `outgoing` arrays of pending applications for the current account. |
| POST | `/api/messenger/friend-requests/{id}/accept` | The recipient accepts and creates a friendship. Returns the accepted application. |
| POST | `/api/messenger/friend-requests/{id}/reject` | The recipient rejects. Returns the rejected application. |
| GET | `/api/messenger/friends` | Returns the current account’s contacts as an array of `user_id`, `username`, and `nickname` objects. |

Writes require `X-Messenger-User-Id` from the displayed profile. The server uses the header only to detect stale account state. A mismatch returns `409` and a missing write header returns `400`. Reads can also send the header to pin the expected account. API responses carry `Cache-Control: no-store`.

An application has `id`, `sender_id`, `sender_username`, `recipient_id`, `recipient_username`, and `status`. Repeated sends, including crossed sends, return the original pending application for its recipient to decide. Repeating the same decision returns the recorded outcome. Trying to send to an existing friend or change a completed decision returns `409`. The contact pane uses the website’s paginated `GET /api/auth/users/search` directly.

## Friend-pair transactions

For private chats and relationship changes, inject `FriendPairLock` and call `acquire(actorId, peerId)` inside the operation’s `@Transactional` method. Use the returned `low()` and `high()` values to look up the unique row in `messenger_friendships(user_low, user_high)`. Acquire the pair lock before checking friendship or block state and hold it through the write. Apply the same ordering to blocking, unblocking, and invalidating pending rows in `messenger_friend_requests`, whose `user_low` and `user_high` columns are derived from the participants.

## Private conversations

The conversation API uses the same website session and account header as the profile API.
A conversation remains available to its two participants after friendship ends.
Only friends can open via the contact endpoint or add new messages.

| Method | Path | Contract |
| --- | --- | --- |
| POST | `/api/messenger/conversations` | JSON `{"user_id":"peer-id"}`. Returns the existing or newly opened conversation summary. Returns `403` when the pair are no longer friends. |
| GET | `/api/messenger/conversations` | Returns the caller's conversation summaries in descending activity order. Each has `id`, `peer_id`, `peer_username`, `peer_nickname`, `can_send`, nullable `last_message`, and `unread_count`. |
| POST | `/api/messenger/conversations/{id}/messages` | JSON with UUID `client_message_id` and nonblank `text` up to 4,000 characters. Returns the committed message. Same sender, conversation, key and text return the original message. Same key with different text returns `409`. New sends require current friendship. |
| GET | `/api/messenger/conversations/{id}/messages` | Returns `{messages, has_more}`. Default is the latest page. Use exclusive `before` to page back, or exclusive `after` to catch up (`0` starts at the beginning). Both directions return ascending cursors. `limit` defaults to 50 and accepts 1–100. |
| PUT | `/api/messenger/conversations/{id}/read` | JSON `{"cursor":12}`. Returns `{read_cursor}` with the caller's resulting position. Older writes are safe and a cursor beyond the conversation's latest message returns `400`. |

A message contains `id`, conversation-local `cursor`, `sender_id`, `text`, and `created_at`.
Conversation-scoped reads and writes return `404` for callers outside the pair.
Unread counts include only messages from the other participant after the caller's read cursor.

Friendship and conversation mutations that change send eligibility must acquire `FriendPairLock.acquire(userA, userB)` within the same transaction before checking or changing friendship state. Conversation history has no foreign key to the friendship row.

## Realtime delivery

Forward `/ws/messenger` through the website proxy with HTTP/1.1, `Upgrade` and `Connection` headers, the public host in `Host`, and the public scheme and port in `X-Forwarded-Proto` and `X-Forwarded-Port`. Keep the Java listener behind that proxy.

The browser connects to `/ws/messenger?user_id=<displayed-account>` using its website session cookie and the website origin. The server checks both at upgrade and uses the displayed account only to detect a stale page. It validates the original cookie again before each notification and checks idle connections periodically (30 seconds between checks under light use).

The socket emits `{"type":"messages_changed"}` after registration and when a new message commits for either participant. Notifications may coalesce. On each notification the page refreshes recents and retrieves newer messages through `GET /api/messenger/conversations/{id}/messages?after=<cursor>`. The HTTP endpoints enforce membership and store the read cursor.

## Run two instances locally

Build the JAR using the single-instance setup above. Start a local Redis server on loopback port 6379 and keep the same website URL, website session cookie settings, and PostgreSQL URL and credentials for both instances. Use a Redis server dedicated to this Messenger deployment. Messenger uses the same Pub/Sub channel on both replicas.

In a shell with those settings, start the first instance and wait for it to finish starting so Flyway can initialize the shared schema. Start the second instance in another shell with the same settings.

~~~sh
export MESSENGER_REDIS_ENABLED=true
export SPRING_DATA_REDIS_URL=redis://127.0.0.1:6379
MESSENGER_PORT=8081 java -jar messenger/target/messenger-0.1.0-SNAPSHOT.jar
# In the second shell, export the same settings and use port 8082.
MESSENGER_PORT=8082 java -jar messenger/target/messenger-0.1.0-SNAPSHOT.jar
~~~

On Windows, set the variables with PowerShell's `$env:NAME = 'value'` syntax, including `$env:MESSENGER_PORT = '8081'` in the first shell and `$env:MESSENGER_PORT = '8082'` in the second.

Add both loopback listeners to the website proxy's Messenger upstream. Use that upstream for the three Messenger routes listed above and keep the WebSocket upgrade and forwarded-origin headers. The website still handles sign-in and `/api/auth/`. HTTP requests and WebSockets can land on different replicas. PostgreSQL stores the message and cursor. Redis publishes a change hint after commit, and the recipient fetches the message through its history endpoint. If Redis is unavailable, committed messages remain readable and the visible page periodically catches up through HTTP.

To verify that a send reaches a WebSocket on another instance, run the [local benchmark](benchmark/README.md) with two replicas. It pins sends to the first replica and the recipient's WebSocket and history reads to the second. For ordinary single-instance operation, leave Redis disabled by omitting `MESSENGER_REDIS_ENABLED` or setting it to `false`.

## Friend deletion and blocks

These routes use the same website session and account header as the conversation API.

| Method | Path | Contract |
| --- | --- | --- |
| DELETE | `/api/messenger/friends/{userId}` | Removes the friendship for both accounts. Returns `204`, including on repeat. |
| GET | `/api/messenger/blocks` | Returns only the caller's outgoing blocks, each with `user_id` and `username`. |
| PUT | `/api/messenger/blocks/{userId}` | Blocks the website user, removes any friendship, and cancels pending requests for the pair in one transaction. Returns `204`. |
| DELETE | `/api/messenger/blocks/{userId}` | Removes the caller's block, if present. Returns `204`. |

Requests in either direction return `409` while at least one block exists. Cancelled requests cannot be accepted after unblocking. The two participants can still read their history and resume the same conversation after a new request is accepted.

## Backup and restore

Use PostgreSQL client tools from the same major version as the server. Set `PGHOST` and `PGPORT` for the target PostgreSQL server and use your usual libpq authentication. In this example, `postgres` is the database administrator and `messenger` is the application role. Create the restore database from `template0` before pointing any Messenger instance at it.

```sh
pg_dump --username=messenger --format=custom --file=messenger.dump --dbname=messenger
createdb --username=postgres --template=template0 --owner=messenger messenger_restore
pg_restore --username=messenger --single-transaction --no-owner --no-privileges \
  --dbname=messenger_restore messenger.dump
```

Start the same Messenger JAR with `MESSENGER_DB_URL` pointing at `messenger_restore`. Confirm Flyway validates the restored schema and read a saved profile and conversation through the authenticated API. The archive includes Flyway history and Messenger data. Back up the website's account store separately and preserve the same website user IDs when restoring it.

## Local smoke record

On December 8, 2026, Messenger passed a local smoke test on Java 17, PostgreSQL 17.12, and nginx 1.30.8. nginx served the website and Messenger over HTTP on loopback port 80. The website fixture ran the real frontend and auth routes with temporary accounts. A separate smoke test verified the WebSocket upgrade and initial notification on port 58130 with explicit port forwarding.

- **Empty database.** Flyway applied V1–V4 on startup.
- **Same-origin browser and API.** Three isolated Edge sessions entered from the website link. The conversation pane stayed empty until selection. Profile and directory requests, friend acceptance, live delivery, retry deduplication, offline cursor recovery, monotonic read position, outsider isolation, and session revocation passed.
- **Relationships.** Deleting a friend stopped new sends and preserved history. Reciprocal blocks prevented new requests after one side unblocked. After both sides unblocked and accepted a new request, they reopened the original conversation.
- **Restore.** After restoring into a separate empty database, the same JAR validated V1–V4. The saved profile and all three messages were visible through the authenticated API, and the browser rendered the restored conversation.

## Tests

Set the database variables to a disposable PostgreSQL database and run `./mvnw -f messenger/pom.xml test`. Tests run the app on a random local port and provide their own HTTP website-session fixture. They exercise the public HTTP and WebSocket endpoints, including cursor recovery and session revocation. To build the runnable JAR separately, use `./mvnw -f messenger/pom.xml package -DskipTests`.
