# Messenger

Messenger is a standalone Java 17 Spring Boot app. From the repository root, point the Maven Wrapper at its own POM.

```sh
export MESSENGER_WEBSITE_URL=http://127.0.0.1:8000
export MESSENGER_DB_URL=jdbc:postgresql://127.0.0.1:5432/messenger
export MESSENGER_DB_USER=messenger
export MESSENGER_DB_PASSWORD='your database password'
./mvnw -f messenger/pom.xml package
java -jar messenger/target/messenger-0.1.0-SNAPSHOT.jar
```

On Windows, use `mvnw.cmd` and set the same environment variables in PowerShell. The service binds to `127.0.0.1:8081` by default. Set `MESSENGER_BIND_ADDRESS` or `MESSENGER_PORT` to override it. The website proxy should forward `/messenger/` and `/api/messenger/` on the website origin. The service also redirects `/messenger` to `/messenger/`.

Create a PostgreSQL database and give the Messenger role permission to create tables in its schema. Flyway applies `V1__messenger_profiles.sql` on startup. Keep subsequent migrations in `src/main/resources/db/migration` with increasing versions. A profile row is created on the first edit. Use the website's opaque string `user_id` to reference accounts, including users with no Messenger profile row.

## Browser and API

`/messenger/` serves the profile sidebar. Insert future sidebar lists after `#messenger-profile` within `#messenger-sidebar`. The sibling `#messenger-pane` starts empty. The page clears private profile state when hidden or navigated away from and rechecks the session when shown, focused, or kept visible for 30 seconds.

Every protected request uses an HTTP GET to `${MESSENGER_WEBSITE_URL}/api/auth/session`. Messenger forwards the website session cookie (`introduceai_session` by default, configurable with `MESSENGER_WEBSITE_COOKIE`). It requires `authenticated: true`, a nonempty string `user_id` and `username`, and a future numeric `expires_at` in Unix seconds. Absent, revoked, and expired sessions return `401`. Upstream failures, timeouts, and invalid session responses return `503`. Handler methods read the verified identity with `@RequestAttribute(WebsiteSession.REQUEST_ATTRIBUTE) WebsiteSession session`.

| Method | Path | Contract |
| --- | --- | --- |
| GET | `/api/messenger/profile` | Returns `user_id`, `username`, `nickname`, `signature`, and nullable `avatar_url`. Until edited, the nickname is the website username and the signature is empty. |
| PUT | `/api/messenger/profile` | JSON with both `nickname` (1–64 characters) and `signature` (0–160 characters). Returns the updated profile. |
| GET | `/api/messenger/profile/avatar` | Returns the current account's PNG avatar, or `404` if none is set. |
| PUT | `/api/messenger/profile/avatar` | Raw PNG or JPEG with its image content type. Up to 2 MiB and 2048 pixels per edge. The server stores a normalized PNG with a maximum edge of 512 pixels and returns the updated profile. |

Writes require `X-Messenger-User-Id` from the displayed profile. The server uses the header only to detect stale account state. A mismatch returns `409` and a missing write header returns `400`. Reads can also send the header to pin the expected account. API responses carry `Cache-Control: no-store`.

## Tests

Set the database variables to a disposable PostgreSQL database and run `./mvnw -f messenger/pom.xml test`. Tests run the app on a random local port and provide their own HTTP website-session fixture. They exercise the browser entry point and public profile API through HTTP. To build the runnable JAR separately, use `./mvnw -f messenger/pom.xml package -DskipTests`.
