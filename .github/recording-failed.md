Until it records again, the Dawn patch's CI replays an older snapshot, and new cosmetics aren't added to
`cosmetics.json`. This issue closes itself after the next successful run.

- **Sign-in failing** (Microsoft or Xbox Live refusing the refresh token): the test account's token expired or was
  revoked. Make a new one with `verity account ci-token <name>` and replace the `VERITY_MSA_REFRESH_TOKEN` secret in the
  `verity-account` environment, here and in the other data repositories.
- **Sanitize refusing the recording** ("can't be replayed", or "extend Sanitizer"): Dawn changed what it asks for or
  sends. Record locally with `scripts/record.sh` and compare.
- **No loadout change** in the "Stop the recorder" step: the test account needs a Dawn cosmetic it owns.
- **Dawn never loaded** (the "Check that Dawn loaded" step failed): Dawn's loader couldn't download its libraries,
  usually because Maven Central rate-limited the runner (HTTP 429). Twice in a row is unusual: check whether the listed
  URLs still exist.
