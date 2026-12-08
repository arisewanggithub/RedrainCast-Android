# Native package verification

`verify-native-candidate.py` checks the standard FFmpeg Prefab AAR contract
offline. It is not a dependency override, release-publication verifier, or
approval to publish. The application is pinned to the published three-ABI r5
AAR and its checked-in SHA-256.

Run the focused checks without Gradle, native compilation, or network access:

```powershell
python -B tools\native-candidate-test.py
```

They cover exact report identities, explicit SHA-256 matching, duplicate-free
finite JSON, bounded ZIP inventories, Windows-safe member paths,
encryption/symlink rejection, case aliases and file/directory collisions,
fresh-only extraction, static archive structure, and every object's ELF class,
endianness, relocatable type and ABI machine.

## Published r5 package

The normal application dependency is
`dev.redraincast.native:ffmpeg-pcm-android:7.1.3-r5@aar`, pinned in
`third_party/ffmpeg-pcm-android-7.1.3-r5.sha256`. The `release-candidate`
contract checks its three ABIs, Prefab/source configuration, per-ABI source
and toolchain identities, AAR file hashes, archive object counts, and
whole-archive/no-undefined smoke receipts with 16 KiB alignment. The producer
retained the `release-candidate` label in the published package metadata;
the label is a contract identity, not a publication-status assertion.

```powershell
python -B tools\verify-native-candidate.py --contract release-candidate --verify-only --aar <published-r5-aar> --sha256 <reviewed-r5-sha256> --provenance <published-sidecar> --provenance-sha256 <reviewed-sidecar-sha256> --ndk <installed-consumer-ndk>
```

The application build independently runs this verifier against the checked-in
r5 pin and embedded provenance before native configuration. The optional
sidecar check above additionally compares the published sidecar to the embedded
receipt. Do not substitute a local repository, file dependency, or checksum
override for ordinary builds.

## Optional private candidate route

The verifier also retains the `historical-standard` contract for the published
r3 package. It does not invent producer tool identities absent from that
historical receipt. Private candidate preparation is separate from the
ordinary pinned production dependency.

```powershell
python -B tools\verify-native-candidate.py --contract release-candidate --verify-only --aar <reviewed-r5-aar> --sha256 <reviewed-r5-sha256> --provenance <reviewed-sidecar> --provenance-sha256 <reviewed-sidecar-sha256> --ndk <installed-consumer-ndk>
```

For private consumer checks, first produce the verifier's checked extraction
and report with `--output <fresh-verification-root>`. The preparation tool
accepts only exact three-ABI verifier reports: its legacy `published` field
distinguishes the historical r3 contract from the r5 contract and does not
establish whether an r5 package has been published.
The report's verifier hash, archive checksum, payload hashes, ABI set and
metadata identity are all carried into the preparation record.

Only a fresh private source snapshot may apply the candidate-only Gradle/CMake
overlays. The test basename listed in the tools must be excluded before
inventory, reading, hashing, copying, or compilation. Existing snapshots and
artifacts remain immutable.

The Git provider inventory excludes generated `build`, `.cxx`, `bin`, `obj`,
`.gradle`, `.kotlin`, and `.idea` directories at any depth, and the project's
root `build-*` and `app/build-*` output roots, including tracked entries.
Other untracked, non-ignored sources and assets remain eligible. Review the
filtered inventory and count; the count alone does not establish its identity.
Keep private preparations and verification outputs outside the source tree.

```powershell
python -B tools\prepare-native-candidate.py --source <reviewed-frozen-source> --inventory-repo <git-source-provider> --expected-file-count <reviewed-count> --verified-candidate <fresh-verification-root> --candidate-sha256 <reviewed-aar-sha256> --output <fresh-private-root>
Set-Location <fresh-private-root>\source
.\gradlew.bat --offline --no-daemon --no-build-cache --max-workers=2 --init-script ..\controlled-native.init.gradle -PcontrolledCandidateRoot=<fresh-private-root> -PcontrolledPreparationSha256=<reviewed-preparation-json-sha256> --dry-run :app:assembleDebug :app:assembleRelease :app:lintDebug
```

Preparation records every copied source input hash, the exact report and
payload hashes, and the overlay hashes. It also materializes the exact
hash-bound `tools/verify-native-candidate.py` that the unchanged Gradle package
verification task references; a conflicting verifier in the frozen snapshot is
rejected. Its CMake wrapper includes the frozen
production CMake file unchanged: Gradle Prefab supplies the selected candidate
package while the app continues to build only its JNI wrapper and bundled
Opus. The private init script substitutes the candidate only in the snapshot's
`implementation` configuration; the normal pinned r5 verification
configuration remains intact. It keeps all three ABI filters, requires the
exact snapshot and inputs, disables test variants/test-source lint, and refuses
test tasks or FFmpeg source-build tasks. Actual compiler input collections and
generated BuildConfig hashes are checked before compilation.

The dry run is not a build or approval. Any separately authorized private
consumer build must use fresh output roots, retain its compiler/native/link
receipts, and verify final ELF machines, 16 KiB LOAD alignment, dependencies,
and APK ABI set. Do not publish, change the shipping package pin, or claim
runtime qualification from this private route.

## Source and relinking materials

The package verifier proves bytes and recorded package receipts; it does not
itself satisfy an application's LGPL distribution obligations. For each
distributed application retain the corresponding FFmpeg source archive,
checksum, build/configuration and applicable instrumentation materials, the
matching FFmpeg static archives and headers, and the exact per-ABI unstripped
`resampler_jni.cpp.o`, app link command, and consumer toolchain identity needed
to relink the application shared object. Keep these records tied to the exact
released AAR and app build; do not infer missing producer or consumer
provenance from a verifier PASS. See [FFmpeg build and source/relink
information](../third_party/FFMPEG.md).
