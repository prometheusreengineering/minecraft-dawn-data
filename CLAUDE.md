# CLAUDE.md

Recorder, publishing filter and replay for the Prometheus Dawn patch (`prometheusreengineering/minecraft-dawn`). Read
`README.md` (what's published and how) and `CONTRIBUTING.md` (how Dawn is redirected, recorded, filtered and replayed)
first. minecraft-essential-data is the model this follows: the README, CONTRIBUTING, issue forms, PR template, licence
(AGPL-3.0-or-later) and workflows have the same layout there, so change both together.

- **The account never meets unmerged code.** `record.yml` runs on main only, in the `verity-account` environment
  (deployment branches: main), with no `pull_request` trigger. The token reaches only its Verity step. `build.yml` is the only thing that runs a pull request's code: no
  secrets, no game.
- **Recordings are raw until filtered.** `dawn-replay` never records headers, and it redacts login calls, token fields
  and JWTs (`Redaction`), but a raw recording still holds the account's session. Never commit one (`.gitignore` has
  `recording*.jsonl`); only `Sanitizer`'s output may be published, and it's never committed to main either (it goes to
  the snapshot branch, like essential-data's).
- **`Sanitizer` is an allowlist and must stay one:** a new endpoint, field or channel is dropped or blanked until it's
  listed there. When Dawn needs one, add it with a case in `SanitizerTest` showing what personal data around it is still
  removed. Never loosen `Sanitizer.check`.
- **The recording format is the contract with replay mode**; it's documented in `RecordingWriter` (read back by
  `Recording`), and both live here.
- **Replay is played from what was recorded, not invented:** `ReplayBackend` answers from the recording and makes up
  only what is never recorded (login, the test token) or what a session changes (the equipped loadout and its event).
  When it lacks an answer, record one rather than hard-coding a body.
- **Redirecting Dawn:** don't target Dawn's classes. Its client is obfuscated anew in every build and Dawn Loader
  downloads the newest at startup. The redirect is name resolution plus trust (`replay-agent`), which depends only on
  the host name and port 443. The agent is Java 8 (Dawn's oldest builds run on it) but `ReplayResolverProvider`
  (Java 18): keep Java 9+ API out of the rest, and run `AgentJvmTest` with `REPLAY_JVMS` listing a Java 8 and 17 home.
- **What was read from Dawn's client** (verify again when Dawn changes):
  - The websocket is Netty to `api.dawn.gg:443`. Its SslContext has a null TrustManagerFactory (the JDK default), the
    endpoint identification is HTTPS, and it sends `Authorization: Bearer <token>`.
  - `DAWN_ACCESS_TOKEN` / `DAWN_REFRESH_TOKEN` are read as a system property, then env.
  - The token's `sub` is read without checking its signature. The client has no `Signature`/`Mac` use and no custom
    trust manager.
  - Login replies: `minecraft/server-id` is `{token}`, `has-joined` is `{token, refreshToken, expiresIn, user?}`, and
    `auth/refresh` takes `{refreshToken}` and gives `{accessToken, refreshToken, expiresIn, userId: {value}, displayName}`.
    User ids are UUIDs (`UUID.fromString`).
  - The websocket is JSON: `welcome`; `subscribe {channel, id}`, answered `subscribed` or `error {code, message}`;
    `event {channel, event_id, event_time, event_type, payload}`; `ping`, answered `pong`. Equipping is REST
    (`PUT cosmetics/equipped {slots}`), followed by a `cosmetics.loadout.changed` event and a refetch.
- **Tests:** `SanitizerTest` and `ServeServerTest` share a made-up session with everything a real one can leak; extend it
  rather than testing against a real recording. `AgentEndToEndTest` starts a JVM with the packaged agent, so it runs only in a full `mvn package` (skipped
  in an IDE). `DawnLikeClient` copies Dawn's connect code; keep it in step with Dawn's.
- **Building locally:** Maven isn't on PATH on the maintainer's machine; use IntelliJ's
  (`"/c/Program Files/JetBrains/IntelliJ IDEA 2025.3/plugins/maven-plugin/lib/maven3/bin/mvn.cmd"`) with a Java 21+
  `JAVA_HOME`. Windows' curl can't test the recorder with `--cacert` alone (Schannel wants revocation info the test CA
  doesn't have): add `--ssl-no-revoke`.
- **Code style:** Java 21 (replay-agent: Java 8); match the surrounding code; sparse comments that explain why. Conventional Commits.
