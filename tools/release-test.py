#!/usr/bin/env python3
"""Focused release tooling tests; no Gradle, device or private credentials."""
import importlib.util
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

spec = importlib.util.spec_from_file_location("kit", Path(__file__).with_name("release-kit.py"))
kit = importlib.util.module_from_spec(spec)
spec.loader.exec_module(kit)
guard_spec = importlib.util.spec_from_file_location("guard", Path(__file__).with_name("release-guard.py"))
guard = importlib.util.module_from_spec(guard_spec)
guard_spec.loader.exec_module(guard)

RULE = """build /build/libscreencopy_resampler.so: CXX_SHARED_LIBRARY_LINKER__screencopy_resampler_RelWithDebInfo object.o
  LANGUAGE_COMPILE_FLAGS = -g -O2 -DNDEBUG -march=armv7-a -mthumb
  LINK_FLAGS = -static-libstdc++ -Wl,--no-undefined -Wl,-z,max-page-size=16384 -Wl,--exclude-libs,ALL
  LINK_LIBRARIES = /cache/swresample/libswresample.a /cache/avutil/libavutil.a -lm -lm -latomic -lm
  TARGET_FILE = /build/libscreencopy_resampler.so
"""


class ReleaseTests(unittest.TestCase):
    def test_release_suffix_infers_prerelease_status(self):
        for version in ("0.5.0-alpha.1", "0.5.0-beta.2", "0.5.0-rc.1"):
            with self.subTest(version=version):
                self.assertTrue(guard.is_prerelease(version))
                self.assertTrue(guard.validate_release_tag("v" + version, version))
        for version in ("0.0.0", "0.5.0", "1.10.100"):
            with self.subTest(version=version):
                self.assertFalse(guard.is_prerelease(version))
                self.assertFalse(guard.validate_release_tag("v" + version, version))

    def test_noncanonical_or_unsafe_release_versions_are_rejected(self):
        for version in ("0.5.0_pre-release", "0.5.0-rc", "0.5.0-rc.0", "0.5.0-rc.01",
                        "00.5.0", "0.05.0", "0.5.00", "0.5.0-RC.1", "v0.5.0",
                        "0.5.0+build", "0.5.0-rc.1/../../", "1" * 80 + ".0.0"):
            with self.subTest(version=version), self.assertRaises(ValueError):
                guard.is_prerelease(version)

    def test_tag_and_embedded_apk_version_cannot_have_different_channels(self):
        for tag, apk in (("v0.5.0-rc.1", "0.5.0"), ("v0.5.0", "0.5.0-rc.1"),
                         ("v0.5.0-rc.1", "0.5.0-rc.2"), ("v0.5.0-beta.1", "0.5.0-rc.1"),
                         ("0.5.0", "0.5.0")):
            with self.subTest(tag=tag, apk=apk), self.assertRaises(ValueError):
                guard.validate_release_tag(tag, apk)

    def test_relink_kit_accepts_the_same_stable_and_prerelease_versions(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            output = root / "existing.tar.gz"
            output.write_bytes(b"existing")
            for version in ("0.5.0", "0.5.0-rc.1"):
                with self.subTest(version=version), self.assertRaisesRegex(ValueError, "Output must not already exist"):
                    kit.build(SimpleNamespace(version=version, repo=root, output=output, cache=root / "cache"))

    def test_relink_kit_rejects_bad_versions_before_download_or_filesystem_access(self):
        with self.assertRaises(ValueError):
            kit.build(SimpleNamespace(version="0.5.0_pre-release"))

    def test_sdk37_and_legacy_signer_certificates_are_accepted(self):
        digest = "a" * 64
        for label in ("Signer #1", "V2 Signer:", "V3 Signer:", "V3.1 Signer:"):
            with self.subTest(label=label):
                self.assertEqual(digest, guard.validate_certificate(
                    label + " certificate SHA-256 digest: " + digest + "\n", digest))
        report = ("V2 Signer: certificate SHA-256 digest: " + digest.upper() + "\n" +
                  "V3 Signer: certificate SHA-256 digest: " + digest + "\n")
        self.assertEqual(digest, guard.validate_certificate(report, digest))

    def test_wrong_or_additional_signer_is_rejected(self):
        report = ("V2 Signer: certificate SHA-256 digest: " + "a" * 64 + "\n" +
                  "V3 Signer: certificate SHA-256 digest: " + "b" * 64 + "\n")
        with self.assertRaises(ValueError):
            guard.validate_certificate(report, "a" * 64)
        with self.assertRaises(ValueError):
            guard.validate_certificate("Signer #1 certificate SHA-256 digest: " + "b" * 64, "a" * 64)

    def test_missing_signer_or_source_stamp_alone_is_rejected(self):
        for report in ("", "Source Stamp certificate SHA-256 digest: " + "a" * 64):
            with self.subTest(report=report), self.assertRaises(ValueError):
                guard.validate_certificate(report, "a" * 64)

    def test_invalid_approved_certificate_is_rejected(self):
        with self.assertRaises(ValueError):
            guard.validate_certificate("V2 Signer: certificate SHA-256 digest: " + "a" * 64, "short")

    def test_exact_reviewed_android_main_is_accepted(self):
        sha = "a" * 40
        environment = {
            "GITHUB_EVENT_NAME": "workflow_dispatch",
            "GITHUB_REPOSITORY": "arisewanggithub/RedrainCast-Android",
            "GITHUB_REF": "refs/heads/main", "GITHUB_SHA": sha, "REVIEWED_COMMIT": sha,
        }
        guard.validate_revision(environment, sha, sha)

    def test_forks_pull_requests_branches_and_unreviewed_revisions_are_rejected(self):
        sha = "a" * 40
        environment = {
            "GITHUB_EVENT_NAME": "workflow_dispatch",
            "GITHUB_REPOSITORY": "arisewanggithub/RedrainCast-Android",
            "GITHUB_REF": "refs/heads/main", "GITHUB_SHA": sha, "REVIEWED_COMMIT": sha,
        }
        invalid = [
            {"GITHUB_EVENT_NAME": "pull_request"},
            {"GITHUB_EVENT_NAME": "pull_request_target"},
            {"GITHUB_REPOSITORY": "another-owner/RedrainCast-Android"},
            {"GITHUB_REF": "refs/heads/unfinished"},
            {"GITHUB_REF": "refs/tags/v0.4.6"},
            {"GITHUB_SHA": "b" * 40},
            {"REVIEWED_COMMIT": ""},
            {"REVIEWED_COMMIT": "a" * 7},
            {"REVIEWED_COMMIT": "b" * 40},
        ]
        for change in invalid:
            with self.subTest(change=change), self.assertRaises(ValueError):
                guard.validate_revision(dict(environment, **change), sha, sha)
        for checkout, main in (("b" * 40, sha), (sha, "b" * 40)):
            with self.subTest(checkout=checkout, main=main), self.assertRaises(ValueError):
                guard.validate_revision(environment, checkout, main)

    def metadata(self, text):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "build.ninja"
            path.write_text(text)
            return kit.link_metadata(path)

    def test_exact_flags_and_archive_order(self):
        _, flags, system = self.metadata(RULE)
        self.assertIn("-march=armv7-a", flags)
        self.assertEqual(["-lm", "-lm", "-latomic", "-lm"], system)

    def test_windows_archive_paths_are_not_published(self):
        _, flags, system = self.metadata(RULE.replace("/cache/", "C:/cache/"))
        kit.privacy_check((" ".join(flags + system)).encode())

    def test_cmake4_ninja_link_dependency_is_not_published(self):
        dep = "CMakeFiles/screencopy_resampler.dir/link.d"
        rule = RULE.replace("  LINK_FLAGS =", "  DEP_FILE = " + dep + "\n  LINK_FLAGS =")
        rule = rule.replace("-Wl,--exclude-libs,ALL", "-Wl,--exclude-libs,ALL -Xlinker --dependency-file=" + dep)
        _, flags, _ = self.metadata(rule)
        self.assertNotIn("-Xlinker", flags)
        kit.privacy_check(" ".join(flags).encode())
        for invalid in (rule.replace("DEP_FILE = " + dep, "DEP_FILE = other"),
                        rule.replace("--dependency-file=" + dep, "--dependency-file=/private/link.d"),
                        rule.replace("-Xlinker", "-Xlinker -Xlinker"),
                        rule.replace("-Xlinker", "--dependency-file=other -Xlinker")):
            with self.subTest(rule=invalid), self.assertRaises(ValueError):
                self.metadata(invalid)

    def test_missing_no_undefined_rejected(self):
        with self.assertRaises(ValueError):
            self.metadata(RULE.replace("-Wl,--no-undefined ", ""))

    def test_unexpected_library_rejected(self):
        with self.assertRaises(ValueError):
            self.metadata(RULE.replace("-latomic", "-lprivate"))

    def test_archive_reorder_rejected(self):
        with self.assertRaises(ValueError):
            self.metadata(RULE.replace(
                "/cache/swresample/libswresample.a /cache/avutil/libavutil.a",
                "/cache/avutil/libavutil.a /cache/swresample/libswresample.a"))

    def test_missing_rule_rejected(self):
        with self.assertRaises(ValueError):
            self.metadata("")

    def test_flags_cannot_reference_paths_response_files_or_commands(self):
        for value in ("-L/private", "@response", "-Wl,a;echo", "$(secret)", "C:\\private"):
            with self.subTest(value=value), self.assertRaises(ValueError):
                kit.relink.safe_flags(value)

    def test_private_paths_and_tokens_rejected(self):
        for value in (b"C:\\Users\\someone", b"/home/runner/work/private",
                      b"/Users/someone", b"github_pat_secret",
                      b"ghp_abcdefghijklmnopqrstuvwxyz"):
            with self.subTest(value=value), self.assertRaises(ValueError):
                kit.privacy_check(value)

    def test_public_metadata_is_safe(self):
        kit.privacy_check(b'{"version":"0.4.8","source_commit":"abcdef"}')
        kit.privacy_check(b"Android clang https://android.googlesource.com/toolchain/llvm-project")

    def test_all_public_assets_are_strongly_pinned(self):
        self.assertEqual(6, len(kit.ASSETS))
        for value in kit.ASSETS.values():
            self.assertRegex(value, r"^[0-9a-f]{64}$")

    def test_relink_materials_match_consumer_and_shipped_receipts(self):
        root = Path(__file__).resolve().parent.parent
        dependency = (root / "app/build.gradle.kts").read_text(encoding="utf-8")
        versions = re.findall(r"dev\.redraincast\.native:ffmpeg-pcm-android:([^\"@]+)@aar", dependency)
        self.assertEqual(1, len(versions))
        version = versions[0]
        checksum = (root / f"third_party/ffmpeg-pcm-android-{version}.sha256").read_text().strip()
        notice = (root / "app/src/main/assets/licenses/FFmpeg-Build-Source-Relink.txt").read_text(
            encoding="utf-8")

        def receipt(name):
            match = re.search(re.escape(name) + r"\s+SHA-256:\s*([0-9a-f]{64})", notice)
            self.assertIsNotNone(match, "Missing shipped receipt: " + name)
            return match.group(1)

        source = f"ffmpeg-{version.split('-r')[0]}.tar.xz"
        materials = f"redraincast-ffmpeg-{version}-build-materials.tar.gz"
        compliance = f"redraincast-ffmpeg-{version}-compliance.tar.gz"
        self.assertEqual(receipt("AAR"), checksum)
        self.assertIn('"--contract", "release-candidate", "--verify-only"', dependency)
        self.assertEqual({
            f"ffmpeg-pcm-android-{version}.aar": checksum,
            source: receipt(source),
            materials: receipt(materials),
            compliance: receipt(compliance),
            "provenance.json": receipt("provenance.json"),
            "consumer-validation.json": receipt("consumer-validation.json"),
        }, kit.ASSETS)
        release = f"https://github.com/arisewanggithub/RedrainCast-Native/releases/tag/redraincast-ffmpeg-{version}"
        self.assertIn(release, notice)
        self.assertEqual(release.replace("/tag/", "/download/") + "/", kit.BASE)

    def elf(self, alignment="0x4000", machine="AArch64", dynamic=""):
        output = [
            "  Machine: " + machine + "\n",
            "  LOAD 0x0 0x0 0x0 0x123 0x123 R E " + alignment + "\n",
            dynamic,
            "0000000000000010 T Java_example_nativeEntry\n",
        ]
        with patch.object(kit.relink, "run", side_effect=output):
            return kit.relink.elf_info(Path("host"), Path("test.so"), "arm64-v8a")

    def test_exact_16k_alignment_accepted(self):
        self.assertEqual(["Java_example_nativeEntry"], self.elf())

    def test_8k_alignment_rejected(self):
        with self.assertRaises(ValueError):
            self.elf(alignment="0x2000")

    def test_wrong_elf_machine_rejected(self):
        with self.assertRaises(ValueError):
            self.elf(machine="ARM")

    def test_shared_lgpl_or_cpp_dependency_rejected(self):
        for library in ("libswresample.so", "libavutil.so", "libc++_shared.so"):
            with self.subTest(library=library), self.assertRaises(ValueError):
                self.elf(dynamic="NEEDED " + library)

    def test_relative_cmake_target_is_resolved_from_ninja_directory(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            build = root / "app" / ".cxx" / "RelWithDebInfo" / "fixture" / "arm64-v8a"
            build.mkdir(parents=True)
            (build / "build.ninja").write_text(RULE.replace(
                "TARGET_FILE = /build/libscreencopy_resampler.so",
                "TARGET_FILE = libscreencopy_resampler.so"))
            (build / "libscreencopy_resampler.so").write_bytes(b"original")
            objdir = build / "CMakeFiles" / "screencopy_resampler.dir"
            objdir.mkdir(parents=True)
            (objdir / "resampler_jni.cpp.o").write_bytes(b"object")
            shipped = root / "shipped.so"
            shipped.write_bytes(b"stripped")
            destination = root / "published.o"

            def fake_run(*args):
                if args[1] == "--strip-unneeded":
                    Path(args[3]).write_bytes(b"stripped")
                elif args[1] == "--strip-debug":
                    Path(args[-1]).write_bytes(b"object")
                else:
                    self.fail("Unexpected native command")

            with patch.object(kit.relink, "run", side_effect=fake_run), \
                    patch.object(kit.relink, "elf_info", return_value=["Java_example_nativeEntry"]):
                result = kit.collect_object(root, root, "arm64-v8a", shipped, destination, root)
            self.assertEqual(kit.relink.digest(destination), result["object_sha256"])


class ReleaseTagTests(unittest.TestCase):
    repository = "arisewanggithub/RedrainCast-Android"
    tag = "v0.5.0"
    reviewed = "a" * 40

    def ref(self, sha=None, kind="commit"):
        return {"ref": "refs/tags/" + self.tag,
                "object": {"type": kind, "sha": sha or self.reviewed}}

    def test_new_tag_is_atomically_created_at_reviewed_commit_and_read_back(self):
        with patch.object(guard, "github_api", side_effect=[self.ref(), self.ref()]) as api:
            guard.create_release_tag(self.repository, self.tag, self.reviewed)
        self.assertEqual([
            unittest.mock.call(self.repository, "git/refs", "--method", "POST",
                               "-f", "ref=refs/tags/" + self.tag, "-f", "sha=" + self.reviewed),
            unittest.mock.call(self.repository, "git/ref/tags/" + self.tag),
        ], api.call_args_list)

    def test_any_existing_tag_without_a_release_is_rejected_without_overwrite(self):
        for existing in (self.ref(), self.ref("b" * 40), self.ref("c" * 40, "tag")):
            with self.subTest(existing=existing):
                calls = []

                def api(repository, endpoint, *arguments):
                    calls.append((endpoint, arguments))
                    if endpoint == "git/refs":
                        raise subprocess.CalledProcessError(1, ["gh", "api"], stderr="Reference already exists")
                    return existing

                with patch.object(guard, "github_api", side_effect=api), \
                        self.assertRaises(subprocess.CalledProcessError):
                    guard.create_release_tag(self.repository, self.tag, self.reviewed)
                self.assertEqual([("git/refs", ("--method", "POST", "-f",
                    "ref=refs/tags/" + self.tag, "-f", "sha=" + self.reviewed))], calls)

    def test_concurrent_new_tag_creator_fails_instead_of_reusing_winner(self):
        conflict = subprocess.CalledProcessError(1, ["gh", "api"], stderr="Reference already exists")
        with patch.object(guard, "github_api", side_effect=conflict) as api, \
                self.assertRaises(subprocess.CalledProcessError):
            guard.create_release_tag(self.repository, self.tag, self.reviewed)
        self.assertEqual(1, api.call_count)
        self.assertEqual("git/refs", api.call_args.args[1])

    def test_failed_tag_lookup_after_creation_fails_closed(self):
        failure = subprocess.CalledProcessError(1, ["gh", "api"], stderr="Service unavailable")
        with patch.object(guard, "github_api", side_effect=[self.ref(), failure]), \
                self.assertRaises(subprocess.CalledProcessError):
            guard.create_release_tag(self.repository, self.tag, self.reviewed)

    def test_tag_changed_after_creation_or_release_upload_is_rejected(self):
        with patch.object(guard, "github_api", side_effect=[self.ref(), self.ref("b" * 40)]), \
                self.assertRaisesRegex(ValueError, "reviewed commit"):
            guard.create_release_tag(self.repository, self.tag, self.reviewed)
        with patch.object(guard, "github_api", return_value=self.ref("b" * 40)), \
                self.assertRaisesRegex(ValueError, "reviewed commit"):
            guard.verify_release_tag(self.repository, self.tag, self.reviewed)

    def test_annotated_tags_are_peeled_to_commit_not_compared_as_tag_object_shas(self):
        for commit in (self.reviewed, "b" * 40):
            with self.subTest(commit=commit):
                responses = [self.ref("c" * 40, "tag"),
                    {"object": {"type": "tag", "sha": "d" * 40}},
                    {"object": {"type": "commit", "sha": commit}}]
                with patch.object(guard, "github_api", side_effect=responses) as api:
                    if commit == self.reviewed:
                        guard.verify_release_tag(self.repository, self.tag, self.reviewed)
                    else:
                        with self.assertRaisesRegex(ValueError, "reviewed commit"):
                            guard.verify_release_tag(self.repository, self.tag, self.reviewed)
                self.assertEqual("git/tags/" + "d" * 40, api.call_args.args[1])

    def test_missing_ambiguous_malformed_or_cyclic_tag_lookup_fails_closed(self):
        for response in (None, [], {}, {"ref": "refs/tags/other"},
                         self.ref("invalid"), self.ref(kind="tree")):
            with self.subTest(response=response), \
                    patch.object(guard, "github_api", return_value=response), \
                    self.assertRaises(ValueError):
                guard.verify_release_tag(self.repository, self.tag, self.reviewed)
        cyclic = {"object": {"type": "tag", "sha": "c" * 40}}
        with patch.object(guard, "github_api", side_effect=[self.ref("c" * 40, "tag"), cyclic]), \
                self.assertRaisesRegex(ValueError, "Cannot resolve"):
            guard.verify_release_tag(self.repository, self.tag, self.reviewed)

    def test_invalid_tag_repository_or_reviewed_sha_cannot_create_refs(self):
        for repo, tag, sha in (("other/repo", self.tag, self.reviewed),
                              (self.repository, "../bad", self.reviewed),
                              (self.repository, self.tag, "short")):
            with self.subTest(repo=repo, tag=tag, sha=sha), \
                    patch.object(guard, "github_api") as api, self.assertRaises(ValueError):
                guard.create_release_tag(repo, tag, sha)
            api.assert_not_called()


class PublicationContractTests(unittest.TestCase):
    def setUp(self):
        self.root = Path(__file__).resolve().parents[1]
        self.workflow = (self.root / ".github" / "workflows" / "release.yml").read_text()
        self.signing, self.publishing = self.workflow.split("\n  publish:\n")

    def test_write_token_is_confined_to_separate_same_repository_publisher(self):
        self.assertIn("permissions:\n  contents: read\n", self.signing)
        self.assertNotIn("contents: write", self.signing)
        self.assertIn("    needs: release\n", self.publishing)
        self.assertNotIn("inputs.publish", self.workflow)
        self.assertNotIn("source_validated", self.workflow)
        self.assertIn("    permissions:\n      contents: write\n", self.publishing)
        self.assertIn("GH_TOKEN: ${{ github.token }}", self.publishing)
        self.assertIn("persist-credentials: false", self.publishing)
        self.assertNotIn("secrets.", self.publishing)
        self.assertNotIn("RELEASE_PUBLISH_TOKEN", self.workflow)
        self.assertNotIn("RedrainCast-Releases", self.workflow)

    def test_publisher_rechecks_assets_and_source_before_automatic_publication(self):
        self.assertIn("uses: actions/download-artifact@v4", self.publishing)
        self.assertIn("name: release-assets", self.signing)
        self.assertIn("name: release-assets", self.publishing)
        guard_at = self.publishing.index("python3 -B tools/release-guard.py\n")
        sums_at = self.publishing.index("sha256sum --check SHA256SUMS")
        notes_at = self.publishing.index('[[ -s "$notes" ]]')
        upload_at = self.publishing.index('gh release create "$RELEASE_TAG"')
        self.assertLess(guard_at, sums_at)
        self.assertLess(sums_at, upload_at)
        self.assertIn('notes="tools/release-notes-${RELEASE_TAG}.md"', self.publishing)
        self.assertIn('--notes-file "$notes"', self.publishing)
        self.assertLess(sums_at, notes_at)
        self.assertIn("options=(--draft)", self.publishing)
        self.assertIn("options+=(--prerelease)", self.publishing)
        reserve_at = self.publishing.index(
            'python3 -B tools/release-guard.py --release-tag "$RELEASE_TAG" --create-tag')
        download_at = self.publishing.index('gh release download "$RELEASE_TAG"')
        assets_at = self.publishing.index('--asset-reference release-assets --asset-download "$download"')
        main_at = self.publishing.index("python3 -B tools/release-guard.py\n", assets_at)
        verify_at = self.publishing.index(
            'python3 -B tools/release-guard.py --release-tag "$RELEASE_TAG" --verify-tag')
        publish_at = self.publishing.index('gh release edit "$RELEASE_TAG"')
        self.assertLess(sums_at, reserve_at)
        self.assertLess(notes_at, reserve_at)
        self.assertLess(reserve_at, upload_at)
        self.assertLess(upload_at, download_at)
        self.assertLess(download_at, assets_at)
        self.assertLess(assets_at, main_at)
        self.assertLess(main_at, verify_at)
        self.assertLess(verify_at, publish_at)
        self.assertIn("--draft=false", self.publishing[publish_at:])
        self.assertIn('--repo "$GITHUB_REPOSITORY" --verify-tag', self.publishing)
        self.assertNotIn("--target", self.publishing)
        upload = self.publishing[upload_at:]
        for asset in ('"release-assets/RedrainCast-${RELEASE_TAG#v}.apk"',
                      "release-assets/SHA256SUMS", "release-assets/signing-certificate.txt",
                      "release-assets/licenses.tar.gz", "release-assets/android-lgpl-relink.tar.gz"):
            self.assertEqual(1, upload.count(asset))
        self.assertNotIn("*", upload)

    def test_downloaded_asset_set_and_contents_must_match(self):
        names = ("RedrainCast-1.2.3.apk", "SHA256SUMS", "signing-certificate.txt",
                 "licenses.tar.gz", "android-lgpl-relink.tar.gz")
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            reference, downloaded = root / "reference", root / "downloaded"
            reference.mkdir()
            downloaded.mkdir()
            for name in names:
                (reference / name).write_bytes(name.encode())
                (downloaded / name).write_bytes(name.encode())
            guard.verify_release_assets("v1.2.3", reference, downloaded)
            command = [sys.executable, "-B", str(self.root / "tools" / "release-guard.py"),
                       "--release-tag", "v1.2.3", "--asset-reference", str(reference),
                       "--asset-download", str(downloaded)]
            self.assertEqual(0, subprocess.run(command, capture_output=True).returncode)
            for name in names:
                target = downloaded / name
                target.write_bytes(b"modified")
                with self.subTest(asset=name), self.assertRaisesRegex(ValueError, "differs"):
                    guard.verify_release_assets("v1.2.3", reference, downloaded)
                if name == "SHA256SUMS":
                    self.assertNotEqual(0, subprocess.run(command, capture_output=True).returncode)
                target.write_bytes(name.encode())
            target = downloaded / names[0]
            target.unlink()
            with self.assertRaisesRegex(ValueError, "asset set"):
                guard.verify_release_assets("v1.2.3", reference, downloaded)
            target.mkdir()
            with self.assertRaisesRegex(ValueError, "regular files"):
                guard.verify_release_assets("v1.2.3", reference, downloaded)
            target.rmdir()
            target.write_bytes(names[0].encode())
            (downloaded / "unexpected").write_bytes(b"extra")
            with self.assertRaisesRegex(ValueError, "asset set"):
                guard.verify_release_assets("v1.2.3", reference, downloaded)

    def test_publication_stops_if_source_changes_during_upload(self):
        if os.name == "nt":
            git = shutil.which("git")
            bash = Path(git).resolve().parent.parent / "bin" / "bash.exe" if git else None
        else:
            bash = shutil.which("bash")
        if not bash or not Path(bash).is_file():
            self.skipTest("Bash is required to exercise the publication shell")
        script = self.publishing.split("        run: |\n", 1)[1]
        script = "\n".join(line[10:] for line in script.splitlines() if line.startswith("          "))
        mocks = r'''
python3() {
  case "$*" in
    *--asset-reference*) echo CHECK_ASSETS; [[ "$RACE" != assets ]] ;;
    *--create-tag*) echo CREATE_TAG ;;
    *--verify-tag*) echo CHECK_TAG; [[ ! -e tag-moved ]] ;;
    *--release-tag*) echo stable ;;
    *) echo CHECK_MAIN; [[ ! -e main-moved ]] ;;
  esac
}
sha256sum() { :; }
gh() {
  case "$1 $2" in
    "release create")
      case "$RACE" in tag) touch tag-moved ;; main) touch main-moved ;; esac
      echo UPLOADED ;;
    "release download") echo DOWNLOADED ;;
    "release edit") echo PUBLISHED ;;
    *) return 1 ;;
  esac
}
'''
        for race in ("none", "tag", "main", "assets"):
            with self.subTest(race=race), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                (root / "release-assets").mkdir()
                (root / "tools").mkdir()
                (root / "tools" / "release-notes-v1.2.3.md").write_text("notes", encoding="utf-8")
                environment = dict(os.environ, RELEASE_TAG="v1.2.3", RACE=race,
                    GITHUB_REPOSITORY="example/repo", RUNNER_TEMP=".",
                    GITHUB_RUN_ID="1", GITHUB_RUN_ATTEMPT="1")
                result = subprocess.run([str(bash), "-c", mocks + "\n" + script],
                    cwd=root, env=environment, text=True, capture_output=True)
                self.assertIn("DOWNLOADED", result.stdout)
                self.assertIn("CHECK_ASSETS", result.stdout)
                if race == "none":
                    self.assertEqual(0, result.returncode, result.stderr)
                    self.assertIn("PUBLISHED", result.stdout)
                else:
                    self.assertNotEqual(0, result.returncode)
                    self.assertNotIn("PUBLISHED", result.stdout)


if __name__ == "__main__":
    unittest.main()
