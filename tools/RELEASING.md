# Public Android releases

Future APKs and distribution materials belong in
[RedrainCast-Android releases](https://github.com/arisewanggithub/RedrainCast-Android/releases),
alongside the public Android source. GitHub's automatic source archives contain
Android source at the release tag. The workflow uploads only the five reviewed
distribution assets, never debug/test APKs, logs or signing keys.

This configuration applies to new versions only; it does not migrate or
republish historical releases. The product website links to the Android releases
listing, which works before the first release exists. Windows distribution is
unchanged.

## Required configuration and permissions

The manually dispatched `Public Android release` workflow runs on
GitHub-hosted `ubuntu-latest` with JDK 21, the pinned Android SDK/NDK/CMake,
Python 3 and Bash. Signing requires four existing Actions secrets:

- `ANDROID_RELEASE_KEYSTORE_BASE64`: a dedicated production keystore.
- `ANDROID_RELEASE_STORE_PASSWORD`, `ANDROID_RELEASE_KEY_PASSWORD`,
  `ANDROID_RELEASE_KEY_ALIAS`: credentials. Never put them in Git or logs.

The signing/build job keeps `contents: read`. Only the separate `publish` job,
which runs automatically after signing succeeds, receives `contents: write`.
It uses the ephemeral same-repository `GITHUB_TOKEN`, downloads the same signed
assets, verifies checksums and rechecks exact current main. It atomically
creates a new tag at `reviewed_commit` (GitHub's create-ref operation, never an
update/force), verifies the remote tag's peeled commit, and creates a temporary
draft with the five assets. In the same run it downloads all draft assets and
compares their exact names and SHA-256 hashes with the verified build, then
rechecks current main and the tag before automatically publishing the draft.
It rechecks both again afterward. No second run or manual approval is required.
It has no signing-secret inputs.
No cross-repository PAT or `RELEASE_PUBLISH_TOKEN` is needed. Never copy a
personal login token into Actions. Forks, PRs and non-main dispatches cannot
reach signing/publication. No repository permission settings need changing.

Release files use a private per-run/per-attempt directory, with keystore removal
on signing exit and always-run cleanup of that precise directory after artifact
upload. A hard process kill can prevent cleanup; securely remove only that
attempt's leftover directory, never shared runner directories.

Keep an independent durable backup of the production key outside Git. Losing
it prevents future in-place APK updates. Production signing differs from debug
signing; switching certificates can require uninstalling and losing app data.
Do not uninstall or change device signing automatically.

On Windows, `tools\release-signing.ps1 -Directory <outside-Git-directory>
-ConfigureSecrets` creates an RSA-3072 JKS key (CN=RedrainCast, 10,000-day validity)
only if neither key nor credentials exists, or reuses the existing matching pair.
Set `JAVA_HOME` to JDK 21 first. It protects only its new files/staging directory
for the current user and SYSTEM, never the whole destination folder.
Passwords use the OS CSPRNG; keytool receives environment variables and
`gh secret set` receives stdin. Never log/upload the key, credential file or
exports. Temporary Downloads storage is not an independent durable backup.

The pinned production certificate SHA-256 is
`79f906220de117d61c2d15bdfcef179a4e3e48cfa0c76b637c7af986c037fad3`.
Key rotation requires explicit review and a signing-lineage/update plan.

## Exact-build LGPL relink materials

`release-kit.py` produces `android-lgpl-relink.tar.gz` from the same signed build:

- Match its pinned AAR, source and build/compliance materials to the consumed
  package and shipped FFmpeg notice. `release-test.py` checks these identities
  agree; a successful link smoke alone is not a substitute for matching materials.
- SHA-256-pin the public AAR, complete FFmpeg source, configuration/build helpers
  and compliance materials; never compile FFmpeg or access another checkout.
- Prove each JNI ELF matches the APK after the same stripping operation.
- Package matching application-native relocatable objects for all three ABIs,
  removing debug metadata and rejecting developer paths/credential-shaped data.
- Preserve exact NDK/API/ABI, link flags, archive order, static C++ runtime,
  soname and 16 KiB alignment; reject unexpected dependencies.
- Omit CMake's Ninja linker dependency-file bookkeeping from portable relink
  flags; the producer validates its expected path before removing it.
- Relink all ABIs, verify ELF machines/alignment and exact JNI exports, and
  reject unresolved symbols. This is a link/ELF smoke, not a device test.
- Bind APK/object/source hashes and source commit in the manifest and checksums;
  include `relink.py` accepting explicit modified FFmpeg archives.

The kit excludes raw Ninja/compile-command files, logs, signing material,
developer paths and application source (available separately in this repository).
Headers/configuration are included in the public AAR/build materials.
See [kit instructions](release-kit-README.md). Review licensing/privacy contents
before publication; mechanical checks are not legal advice.

## Version identity for future releases

Use the full version consistently in embedded `versionName`, tag and asset:

| Kind | Version | Tag | APK |
|---|---|---|---|
| RC | `0.5.0-rc.1` | `v0.5.0-rc.1` | `RedrainCast-0.5.0-rc.1.apk` |
| Beta | `0.5.0-beta.2` | `v0.5.0-beta.2` | `RedrainCast-0.5.0-beta.2.apk` |
| Alpha | `0.5.0-alpha.1` | `v0.5.0-alpha.1` | `RedrainCast-0.5.0-alpha.1.apk` |
| Stable | `0.5.0` | `v0.5.0` | `RedrainCast-0.5.0.apk` |

Use three canonical numeric components and optional `-alpha.N`, `-beta.N` or
`-rc.N` (positive N, no leading zeroes). No underscores, build metadata or bare
`-rc`. Commit the embedded version before review; the workflow never rewrites it.
Increase `versionCode` for every distributed build, including RC-to-stable.
The workflow derives prerelease status from the suffix and publishes automatically.
Review known limitations before dispatch. Do not alter the historical
plain-version v0.4.6 preview.

## Build, review and publish

1. Validate and review the exact committed current Android `main`, versioned
   release notes, and licensing/privacy contents before dispatch. Preserve
   rendering, shutdown, signing-migration and native/runtime acceptance limits
   in notes; automation is not Windows interoperability or physical-device proof.
   Only manual dispatch on `refs/heads/main` in this repository can sign.
2. Dispatch once with the matching `tag` and full 40-character `reviewed_commit`.
   Dispatch authorizes the signed build and automatic publication. Checkout, dispatch
   and live main must equal that SHA, rechecked before signing and publication.
   If main moves, review the new revision and restart.
3. The workflow runs unit tests, lint, release-tool tests, APK signing and
   verification, and the exact-build relink kit checks before publication.
   The `release-assets` artifact (3-day retention) contains the same five assets
   used by the publisher. The temporary draft is checked and published in the
   same run without additional approval. On this public repository, artifacts
   and workflow logs must not be treated as confidential.
4. After publication, anonymously download all five assets (for example
   `curl.exe -q`, without authentication), compare hashes and verify APK
   signing/version/ABIs and licensing/relink binding. On mismatch, immediately
   report and remediate the public release.

Missing signing prerequisites, write permission or tag conflicts fail explicitly.
Never replace or reuse an existing release or tag, even one at the correct SHA
without a release. Atomic ref creation rejects a concurrent creator too.
Lookup/network errors fail closed. A failure after tag creation may leave that
new tag, a draft, or a public release behind; stop and report it, never
automatically delete, overwrite or retry publication with that tag. If a
pre-publication check fails, the workflow does not publish the draft. Post-publication
verification failures do not undo a public release and require immediate
investigation and remediation. The checks narrow but cannot eliminate races:
an external writer can change main, the tag or draft assets after their checks
and before publication. Restrict write access and coordinate concurrent changes;
the workflow cannot make these operations atomic.
Updated apps check only this repository's stable metadata; until then a 404 is
logged without affecting casting. Already-installed v0.4.18 and older apps still
check the historical repository until manually updated; old binaries/links are
not rewritten by this configuration change.

Do not upload secrets, keys, credential exports, build logs or debug/test APKs.
Signing exports stay outside Git and asset directories.
