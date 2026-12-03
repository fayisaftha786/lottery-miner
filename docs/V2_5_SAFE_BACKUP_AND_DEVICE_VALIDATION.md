# Lottery Miner v2.5 — safe data backup and migration notes

Date: 2026-12-03

## What the app backup contains

The user-triggered ZIP backup includes only:
- The append-only Mainnet header journal, when present.
- An allowlisted set of local configuration and benchmark preferences.
- Public payout-watch metadata (block/transaction identifiers, payout script, confirmation status and masked address).

It never exports wallet seed phrases, private keys, wallet passwords, Android app code, or transient runtime state. The payout address is public destination data, not a signing key.

## Backup integrity and restore gates

- A manifest binds the package name, schema, app version, timestamp, entry names, byte lengths and SHA-256 checksums.
- Restore accepts only the fixed entry whitelist; directory entries, duplicate names, traversal paths, oversized entries, unlisted entries and checksum mismatches are rejected.
- The archive is staged in app-private storage before applying anything.
- Header journals must have complete 80-byte records, stay within the configured header-store maximum and replay successfully from the compiled Bitcoin Mainnet genesis under the current contextual header rules.
- If a local journal already exists, the imported and local journals must be exact prefixes of one another. An unrelated/forked journal is rejected rather than overwritten. A shorter imported journal never replaces a longer local journal.
- Existing payout-watch records are merged by candidate block hash, sorted by found time and limited to the app's ten-record retention policy. Legacy payout statuses are normalized by the existing identity-migration guard when read.
- Mining must be stopped. Automatic Android date/time must be enabled before mining or a restore that validates historical header time rules.

## Important upgrade limitation for an already-installed v2.3 debug build

Android package updates require the signing certificate to match. If an installed v2.3 debug APK and a new APK have different debug certificates, the new APK cannot update it in place. Uninstalling the old package destroys its private header journal and payout history. The new backup screen cannot export data from an older APK that does not contain that screen.

Therefore:
1. Do not uninstall the existing v2.3 app merely to install this build.
2. For a genuine in-place update, use the original matching signing key.
3. If that key is unavailable, first extract old app-private data using an authorized, verified device-debugging method (for a debuggable build, an authorized ADB `run-as` workflow may be possible), verify the copied journal's byte count and SHA-256, and only then consider a fresh install and restore. Do not assume this route is available on a non-debuggable production APK.
4. Keep the original app installed and untouched until the extracted copy is independently verified.

A certificate from an APK is public and cannot recreate the private signing key. Signing secrets must be configured in the repository's protected Actions secrets, never pasted into chat or committed.

### Optional ADB extraction route for an older debuggable install

Only attempt this while the old app is still installed, mining is stopped, and you have authorized USB or wireless debugging. The app must be debuggable for `run-as` to work. From an ADB host with the Android platform tools installed:

```sh
adb devices
adb shell run-as com.lottery.miner ls files
mkdir -p lottery-miner-v23-export
adb exec-out run-as com.lottery.miner cat files/bitcoin-mainnet-headers.dat > lottery-miner-v23-export/bitcoin-mainnet-headers.dat
adb exec-out run-as com.lottery.miner cat shared_prefs/cfg.xml > lottery-miner-v23-export/cfg.xml
adb exec-out run-as com.lottery.miner cat shared_prefs/mined_payout_watch_v1.xml > lottery-miner-v23-export/mined_payout_watch_v1.xml
python3 tools/make_adb_migration_backup.py \
  --header-journal lottery-miner-v23-export/bitcoin-mainnet-headers.dat \
  --config-xml lottery-miner-v23-export/cfg.xml \
  --payout-xml lottery-miner-v23-export/mined_payout_watch_v1.xml \
  --output LotteryMiner-v2.5-migration.zip
```

If any `run-as` command reports that the package is not debuggable, or any required file cannot be read, stop. Do not uninstall the old app or assume its data has been exported. The converter whitelists only known settings and public payout metadata, creates the same checksum-bound ZIP format used by the app, and does not itself prove the headers are valid. The v2.5 app replays the journal from Mainnet genesis during restore.

## Release signing

The CI workflow intentionally produces an unsigned release artifact when protected signing material is not configured. Configure these repository secrets to sign a production release:
- `ANDROID_KEYSTORE_BASE64`
- `ANDROID_KEYSTORE_PASSWORD`
- `ANDROID_KEY_ALIAS`
- `ANDROID_KEY_PASSWORD`

Use the same long-term release key for all future releases. Do not reuse an ephemeral CI debug key as the production signing identity.

## Required physical-device validation before calling v2.5 production-ready

- Keep v2.3 and all old data untouched until the signing/migration path is proven.
- On a spare or backed-up installation, export a ZIP, inspect its manifest, and confirm entry SHA-256 values.
- Restore the ZIP to a clean v2.5 install; verify the imported header journal record count and hash and confirm replay reaches the same tip.
- Test a corrupted manifest, changed archive byte, unknown ZIP entry, path traversal entry, oversized entry and incompatible/forked header journal; each must fail without replacing current data.
- Test payout-history merge, duplicate candidate identity and v2.3 legacy statuses.
- Run on Android 16: 1/2/4/6/8-worker sustained SHA-256d benchmarks and at least a 60-minute thermal/battery/network soak.
- Confirm peers, live tip, nonce coverage, worker telemetry and candidate relay behavior from the actual device.
- No CI test or local benchmark proves Mainnet block discovery or a payout. The miner remains header/SPV-based, not a full validating node.

