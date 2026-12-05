# CLAUDE.md

Recorder and (soon) replay for the Prometheus Dawn patch (`prometheusreengineering/minecraft-dawn`). Read `README.md`
first; minecraft-essential-data is the model this follows.

- **The account never meets unmerged code.** When the record job comes, it runs on main only, in an environment that
  only deploys main, with no `pull_request` trigger. `build.yml` is the only thing that runs a pull request's code: no
  secrets, no game.
- **Recordings are raw until filtered.** `dawn-replay` never records headers, and it redacts login calls, token fields
  and JWTs (`Redaction`), but a raw recording still holds the account's session. Never commit one (`.gitignore` has
  `recording*.jsonl`) or publish one before the allowlist filter exists.
- **The recording format is the contract with replay mode**; it's documented in `RecordingWriter`, and both live here.
- **Redirecting Dawn:** don't target Dawn's classes. Its client is obfuscated anew in every build and Dawn Loader
  downloads the newest at startup. The redirect is name resolution plus trust (`replay-agent`), which depends only on
  the host name and port 443.
- **What was read from Dawn's client** (verify again when Dawn changes):
  - The websocket is Netty to `api.dawn.gg:443`. Its SslContext has a null TrustManagerFactory (the JDK default), the
    endpoint identification is HTTPS, and it sends `Authorization: Bearer <token>`.
  - `DAWN_ACCESS_TOKEN` / `DAWN_REFRESH_TOKEN` are read as a system property, then env.
  - The token's `sub` is read without checking its signature. The client has no `Signature`/`Mac` use and no custom
    trust manager.
- **Tests:** `AgentEndToEndTest` starts a JVM with the packaged agent, so it runs only in a full `mvn package` (skipped
  in an IDE). `DawnLikeClient` copies Dawn's connect code; keep it in step with Dawn's.
- **Building locally:** Maven isn't on PATH on the maintainer's machine; use IntelliJ's
  (`"/c/Program Files/JetBrains/IntelliJ IDEA 2025.3/plugins/maven-plugin/lib/maven3/bin/mvn.cmd"`) with a Java 21+
  `JAVA_HOME`. Windows' curl can't test the recorder with `--cacert` alone (Schannel wants revocation info the test CA
  doesn't have): add `--ssl-no-revoke`.
- **Code style:** Java 21; match the surrounding code; sparse comments that explain why. Conventional Commits.
