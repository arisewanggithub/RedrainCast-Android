#!/usr/bin/env python3
"""Focused offline native candidate checks; no Gradle or native compilation."""
import hashlib
import importlib.util
import io
import json
from pathlib import Path
import stat
import struct
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
import zipfile

sys.dont_write_bytecode = True

spec = importlib.util.spec_from_file_location(
    "candidate", Path(__file__).with_name("verify-native-candidate.py"))
candidate = importlib.util.module_from_spec(spec)
spec.loader.exec_module(candidate)
prepare_spec = importlib.util.spec_from_file_location(
    "prepare", Path(__file__).with_name("prepare-native-candidate.py"))
prepare = importlib.util.module_from_spec(prepare_spec)
prepare_spec.loader.exec_module(prepare)


def object_bytes(abi="x86_64"):
    elf_class, machine = candidate.ABIS[abi]
    data = bytearray(64 if elf_class == 2 else 52)
    data[:7] = b"\x7fELF" + bytes((elf_class, 1, 1))
    struct.pack_into("<HHI", data, 16, 1, machine, 1)
    return bytes(data)


def ar_member(name, body):
    header = (name.ljust(16) + "0".ljust(12) + "0".ljust(6) + "0".ljust(6) +
              "100644".ljust(8) + str(len(body)).ljust(10) + "`\n").encode()
    return header + body + (b"\n" if len(body) % 2 else b"")


def verification_report(metadata, published):
    return {
        "format": 1,
        "aar_sha256": candidate.HISTORICAL_AAR_SHA256 if published else "a" * 64,
        "abis": candidate.NORMAL_METADATA["abis"],
        "compatible": True,
        "published": published,
        "inputs": {"prefab/prefab.json": "b" * 64},
        "metadata": metadata,
        "provenance_sha256": None,
        "verifier_sha256": "c" * 64,
        "checks": ["pinned-package/standard-headers-and-licenses", "all-file-hashes",
                   "every-object-ELF-machine", "defined-standard-SWR3/no-custom-exports"],
        "consumer_link": "NOT RUN",
        "assembly": "NOT RUN",
        "lint": "NOT RUN",
        "runtime": "NOT RUN",
    }


def consumer_cmake_fixture():
    return (
        b"cmake_minimum_required(VERSION 3.22.1)\n"
        b"project(screencopy_audio LANGUAGES C CXX)\n"
        b"add_library(screencopy_opus SHARED opus_jni.cpp)\n"
        b"find_package(redrain_ffmpeg CONFIG REQUIRED)\n"
        b"add_library(screencopy_resampler SHARED resampler_jni.cpp)\n"
        b"target_link_libraries(screencopy_resampler PRIVATE redrain_ffmpeg::swresample)\n"
        b'target_link_options(screencopy_resampler PRIVATE "-Wl,-z,max-page-size=16384")\n'
    )


def normal_receipt_fixture(host="windows-x86_64"):
    abi = "x86_64"
    spec = json.loads(json.dumps(candidate.NORMAL_SPEC))
    digest_text = lambda value: hashlib.sha256(value.encode()).hexdigest()
    helpers = {name: digest_text("helper " + name) for name in
               ("scripts/build.py", "scripts/build.sh", "scripts/common.py", "tests/smoke.c")}
    source = {"repository": candidate.BUILD_REPOSITORY, "base_commit": "a" * 40,
              "dirty_scope": [], "base_commit_contains_dirty_changes": True,
              "files": helpers, "source_input_key": candidate.canonical_sha(helpers)}
    tool_names = {"clang", "ar", "ranlib", "strip", "nm", "readelf", "bash", "make", "ndk_properties"}
    if host == "windows-x86_64":
        tool_names.update(("cxx", "sh", "bash_runtime"))
        path_for = lambda name: "C:\\fixture\\" + name + ".exe"
        work = "E:\\fixture\\stage"
    else:
        tool_names.add("target_cc")
        path_for = lambda name: "/fixture/" + name
        work = "/fixture/stage"
    toolchain = {name: {"path": path_for(name), "sha256": digest_text("tool " + name)}
                 for name in tool_names}
    prefix = work.replace("\\", "/")
    arguments = list(spec["configure_flags"]) + ["--prefix=" + prefix + "/install"]
    configure_inputs = {"spec": spec, "abi": abi, "host": host, "toolchain": toolchain,
                        "configure_arguments": list(spec["configure_flags"]) + ["--prefix=<work>/install"]}
    config_files = {name: digest_text("config " + name)
                    for name in ("config.h", "config_components.h", "ffbuild/config.mak")}
    stage_files = {
        "lib/libswresample.a": digest_text("swresample archive"),
        "lib/libavutil.a": digest_text("avutil archive"),
        "source-inputs.json": hashlib.sha256(json.dumps(source).encode()).hexdigest(),
        "config/config.h": config_files["config.h"],
        "config/config_components.h": config_files["config_components.h"],
        "config/config.mak": config_files["ffbuild/config.mak"],
        "include/libswresample/swresample.h": digest_text("swresample header"),
        "include/libavutil/avconfig.h": digest_text("avconfig header"),
    }
    smoke = {
        "command": [toolchain["clang"]["path"], "-shared", "-Wl,--whole-archive",
                    prefix + "/install/lib/libswresample.a", prefix + "/install/lib/libavutil.a",
                    "-lm", "-Wl,--no-undefined", "-Wl,-z,max-page-size=16384",
                    "-Wl,-z,common-page-size=16384"],
        "natural_exit_code": 0, "stdout_sha256": digest_text("smoke stdout"),
        "stderr_sha256": digest_text("smoke stderr"), "whole_archive": True,
        "no_undefined": True, "load_alignments": [16384],
        "defined_swr_functions": candidate.NORMAL_METADATA["required_functions"],
        "sha256": digest_text("smoke binary"),
    }
    receipt = {
        "abi": abi, "api": 30, "ndk": candidate.NORMAL_METADATA["ndk"], "stl": "none",
        "static": True, "spec": spec,
        "source_key": candidate.canonical_sha({"configure_inputs": configure_inputs, "helpers": helpers}),
        "configure_key": candidate.canonical_sha(configure_inputs), "host": host, "work": work,
        "helper_inputs": helpers, "toolchain": toolchain, "configure_arguments": arguments,
        "config_files": config_files, "upstream_source_inputs": candidate.UPSTREAM_SOURCE_SHA256,
        "elf_machine": candidate.ABIS[abi][1], "compiler": "fixture clang version 18.0",
        "smoke": smoke, "object_counts": {"avutil": 1, "swresample": 1}, "files": stage_files,
    }
    package_files = {}
    for name, value in stage_files.items():
        if name.startswith("lib/"):
            module = "swresample" if "swresample" in name else "avutil"
            target = candidate.module_base(module, abi) + name.split("/")[-1]
        elif name.startswith("include/"):
            module = name.split("/")[1].removeprefix("lib")
            target = candidate.module_base(module, abi) + name
        elif name.startswith("config/"):
            target = "META-INF/build/" + abi + "/" + name.split("/")[-1]
        else:
            target = "META-INF/build/" + abi + "/" + name
        package_files[target] = value
    package_files["META-INF/build/" + abi + "/producer-smoke.json"] = digest_text(
        json.dumps(smoke, sort_keys=True))
    provenance = {"spec": spec, "build_repository": candidate.BUILD_REPOSITORY,
                  "build_commit": source["base_commit"], "abis": {abi: receipt}, "files": package_files}

    class FixtureArchive:
        def read(self, name):
            if name.endswith("/source-inputs.json"):
                return json.dumps(source).encode()
            if name.endswith("/producer-smoke.json"):
                return json.dumps(smoke).encode()
            raise KeyError(name)

    return FixtureArchive(), provenance, receipt


class CandidateTests(unittest.TestCase):
    def candidate_source_fixture(self, root):
        repository, frozen = root / "provider", root / "frozen"
        repository.mkdir()
        subprocess.run(["git", "init", "-q", str(repository)], check=True)
        sources = {
            "app/src/main/cpp/CMakeLists.txt": consumer_cmake_fixture(),
            "app/src/main/assets/config.json": b'{"fixture":true}',
            "app/src/main/assets/sound.bin": b"\x00\xffasset",
            "app/src/build-custom/source.kt": b"legitimate source",
            "app/build.gradle.kts": b"legitimate build script",
        }
        generated = {
            "app/build-integrated-lock-gate-followup/BuildConfig.java": b"generated",
            "app/build-integrated-lock-gate-followup/apk-for-local-test.ap_": b"private fixture",
            "build-local/receipt.json": b"private fixture",
            "app/build/outputs/ignored.bin": b"generated",
            "app/.cxx/cache.bin": b"generated",
            "app/Build-SECOND/BuildConfig.java": b"generated",
            ".gradle/cache.bin": b"generated",
            ".kotlin/cache.bin": b"generated",
            ".idea/workspace.xml": b"private fixture",
            "module/bin/output.bin": b"generated",
            "module/obj/output.bin": b"generated",
        }
        for name, data in {**sources, **generated}.items():
            path = repository / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data)
        # Include both cached and untracked entries, including a forced cached output.
        subprocess.run(["git", "-C", str(repository), "add", "-f", "--",
                        "app/build.gradle.kts", "app/build/outputs/ignored.bin"], check=True)
        for name, data in sources.items():
            path = frozen / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data)
        return repository, frozen, sources, generated

    def test_source_inventory_excludes_generated_roots_not_legitimate_assets(self):
        with tempfile.TemporaryDirectory(dir=Path.cwd()) as directory:
            repository, _, sources, _ = self.candidate_source_fixture(Path(directory))
            self.assertEqual(sorted(sources), prepare.source_paths(repository))

    def test_preparation_uses_filtered_count_and_never_copies_generated_roots(self):
        with tempfile.TemporaryDirectory(dir=Path.cwd()) as directory:
            root = Path(directory)
            repository, frozen, sources, generated = self.candidate_source_fixture(root)
            # Some frozen snapshots contain generated files; others omit them entirely.
            name = "app/build-integrated-lock-gate-followup/apk-for-local-test.ap_"
            unwanted = frozen / name
            unwanted.parent.mkdir(parents=True, exist_ok=True)
            unwanted.write_bytes(generated[name])
            output = root / "prepared"
            with patch.object(prepare, "CMAKE_SHA256",
                              hashlib.sha256(consumer_cmake_fixture()).hexdigest()):
                with self.assertRaisesRegex(ValueError, "Reviewed inventory count changed"):
                    prepare.prepare(frozen, output, repository,
                                    expected_file_count=len(sources) + len(generated))
                self.assertFalse(output.exists())
                prepare.prepare(frozen, output, repository, expected_file_count=len(sources))
            metadata = json.loads((output / "preparation.json").read_text())
            self.assertEqual(set(sources) | {"tools/verify-native-candidate.py"},
                             set(metadata["inputs"]))
            for name, data in sources.items():
                self.assertEqual(data, (output / "source" / name).read_bytes())
            for name in generated:
                self.assertFalse((output / "source" / name).exists())

    def inventory(self, entries):
        stream = io.BytesIO()
        with zipfile.ZipFile(stream, "w") as archive:
            for name, data in entries:
                if isinstance(name, str):
                    entry = zipfile.ZipInfo("placeholder")
                    entry.filename = name
                    name = entry
                archive.writestr(name, data)
        stream.seek(0)
        with zipfile.ZipFile(stream) as archive:
            return candidate.zip_inventory(archive)

    def test_actual_hash_required_and_mismatch_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "candidate.aar"
            path.write_bytes(b"candidate")
            expected = hashlib.sha256(b"candidate").hexdigest()
            self.assertEqual(expected, candidate.check_digest(path, expected))
            for invalid in ("", expected.upper(), "0" * 64):
                with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                    candidate.check_digest(path, invalid)

    def test_zip_rejects_traversal_windows_aliases_and_file_directory_collisions(self):
        for name in ("../escape", "/escape", "C:/escape", "a\\b", "a/../b",
                     "a//b", "a//", "a/CON.txt", "a/file.", "a/file ", "a/\x01"):
            with self.subTest(name=name), self.assertRaises(ValueError):
                self.inventory([(name, b"x")])
        for entries in ([("A/file", b"a"), ("a/File", b"b")],
                        [("a", b"a"), ("a/b", b"b")]):
            with self.subTest(entries=entries), self.assertRaises(ValueError):
                self.inventory(entries)
        self.assertEqual({"prefab/module.json"}, set(self.inventory([("prefab/module.json", b"{}")])))

    def test_zip_rejects_symlinks_and_unbounded_expansion(self):
        link = zipfile.ZipInfo("link")
        link.create_system = 3
        link.external_attr = (stat.S_IFLNK | 0o777) << 16
        with self.assertRaises(ValueError):
            self.inventory([(link, b"target")])
        original = candidate.MAX_TOTAL
        try:
            candidate.MAX_TOTAL = 2
            with self.assertRaises(ValueError):
                self.inventory([("large", b"123")])
        finally:
            candidate.MAX_TOTAL = original

    def test_static_archive_checks_every_object_not_only_first(self):
        valid = b"!<arch>\n" + ar_member("a.o/", object_bytes())
        self.assertEqual(1, candidate.archive_objects(valid, "x86_64"))
        for invalid in (b"!<thin>\n", valid[:-1],
                        valid + ar_member("b.o/", object_bytes("arm64-v8a")),
                        b"!<arch>\n" + ar_member("/", b"symbols"),
                        valid + ar_member("b.o/", b"not ELF")):
            with self.subTest(invalid=invalid[:20]), self.assertRaises(ValueError):
                candidate.archive_objects(invalid, "x86_64")

    def test_gnu_and_bsd_archive_names_do_not_bypass_machine_checks(self):
        gnu = (b"!<arch>\n" + ar_member("//", b"long-object.o/\n") +
               ar_member("/0", object_bytes()))
        bsd = b"!<arch>\n" + ar_member("#1/5", b"obj.o" + object_bytes())
        for archive in (gnu, bsd):
            self.assertEqual(1, candidate.archive_objects(archive, "x86_64"))
            with self.assertRaises(ValueError):
                candidate.archive_objects(archive, "armeabi-v7a")

    def test_duplicate_metadata_fields_rejected(self):
        with self.assertRaisesRegex(ValueError, "Duplicate JSON"):
            candidate.unique_json('{"hook_abi": 1, "hook_abi": 0}')
        with self.assertRaisesRegex(ValueError, "Nonfinite JSON"):
            candidate.unique_json('{"hook_abi": NaN}')

    def test_support3_requires_defined_global_functions_not_references_or_objects(self):
        output = "\n".join(f"  {i}: 00000000 12 FUNC GLOBAL DEFAULT 2 {name}"
                           for i, name in enumerate(candidate.NORMAL_METADATA["required_functions"]))
        candidate.require_global_functions(output)
        for invalid in (output.replace("DEFAULT 2", "DEFAULT UND", 1),
                        output.replace("FUNC", "OBJECT", 1),
                        output.replace("GLOBAL", "WEAK", 1),
                        output + "\n" + output.splitlines()[0]):
            with self.subTest(invalid=invalid[:50]), self.assertRaises(ValueError):
                candidate.require_global_functions(invalid)

    def test_verification_report_identity_distinguishes_unpublished_r5_from_published_r3(self):
        historical = candidate.package_metadata("historical-standard")
        self.assertEqual("historical-standard",
                         candidate.verification_contract(verification_report(historical, True)))
        self.assertEqual("release-candidate",
                         candidate.verification_contract(verification_report(candidate.NORMAL_METADATA, False)))
        invalid = [
            verification_report(historical, False),
            verification_report(candidate.NORMAL_METADATA, True),
            {**verification_report(candidate.NORMAL_METADATA, False), "abis": ["x86_64"]},
            {**verification_report(candidate.NORMAL_METADATA, False),
             "metadata": {**candidate.NORMAL_METADATA, "ndk": "30.0.16248370"}},
        ]
        for report in invalid:
            with self.subTest(report=report), self.assertRaises(ValueError):
                candidate.verification_contract(report)

    def test_normal_archive_checks_all_three_actual_elf_machine_classes(self):
        for abi in candidate.NORMAL_METADATA["abis"]:
            data = b"!<arch>\n" + ar_member("a.o/", object_bytes(abi))
            self.assertEqual(1, candidate.archive_objects(data, abi))
            other = "x86_64" if abi != "x86_64" else "armeabi-v7a"
            with self.subTest(abi=abi), self.assertRaises(ValueError):
                candidate.archive_objects(data, other)

    def test_normal_provenance_requires_exact_clean_three_abi_build_identity(self):
        provenance = {"spec": candidate.NORMAL_SPEC, "build_repository": candidate.BUILD_REPOSITORY,
                      "abis": {abi: {} for abi in candidate.NORMAL_METADATA["abis"]},
                      "build_commit": "a" * 40, "files": {}}
        candidate.normal_provenance(provenance)
        invalid = [
            {**provenance, "spec": {**candidate.NORMAL_SPEC, "schema_version": 1}},
            {**provenance, "spec": {**candidate.NORMAL_SPEC, "extra_cflags": "-O3"}},
            {**provenance, "spec": {**candidate.NORMAL_SPEC, "source_date_epoch": 0}},
            {**provenance, "spec": {**candidate.NORMAL_SPEC, "configure_flags": ["--enable-shared"]}},
            {**provenance, "abis": {"arm64-v8a": {}, "x86_64": {}}},
            {**provenance, "local_source": {}},
            {**provenance, "build_commit": "short"},
        ]
        for value in invalid:
            with self.subTest(value=value), self.assertRaises(ValueError):
                candidate.normal_provenance(value)

    def test_clean_ci_source_inventory_accepts_committed_inputs_without_relabelling_dirty_inputs(self):
        files = {"scripts/build.py": hashlib.sha256(b"fixture committed input").hexdigest()}
        source = {"repository": candidate.BUILD_REPOSITORY, "base_commit": "a" * 40,
                  "dirty_scope": [], "base_commit_contains_dirty_changes": True,
                  "files": files, "source_input_key": candidate.canonical_sha(files)}
        candidate.source_identity(source)
        with self.assertRaisesRegex(ValueError, "actual boolean"):
            candidate.source_identity({**source, "base_commit_contains_dirty_changes": 1})
        with self.assertRaisesRegex(ValueError, "old base commit"):
            candidate.source_identity({**source, "dirty_scope": [
                {"status": "M", "path": "scripts/build.py"}]})

    def test_normal_abi_receipt_requires_complete_source_toolchain_and_link_evidence(self):
        provenance = {"abis": {"x86_64": {}}}
        with self.assertRaisesRegex(ValueError, "Exact nonempty normal ABI source/toolchain/smoke receipt"):
            candidate.normal_abi_receipt(None, provenance, "x86_64", {"avutil": 1, "swresample": 1})

    def test_normal_receipt_binds_source_toolchain_configuration_and_package_hashes(self):
        archive, provenance, receipt = normal_receipt_fixture()
        candidate.normal_abi_receipt(archive, provenance, "x86_64", {"avutil": 1, "swresample": 1})
        original_configure = receipt["configure_key"]
        receipt["configure_key"] = "0" * 64
        with self.assertRaisesRegex(ValueError, "configure key"):
            candidate.normal_abi_receipt(archive, provenance, "x86_64", {"avutil": 1, "swresample": 1})
        receipt["configure_key"] = original_configure
        original_source = receipt["source_key"]
        receipt["source_key"] = "0" * 64
        with self.assertRaisesRegex(ValueError, "source key"):
            candidate.normal_abi_receipt(archive, provenance, "x86_64", {"avutil": 1, "swresample": 1})
        receipt["source_key"] = original_source
        original_alignment = receipt["smoke"]["load_alignments"]
        receipt["smoke"]["load_alignments"] = [4096]
        with self.assertRaisesRegex(ValueError, "LOAD alignments"):
            candidate.normal_abi_receipt(archive, provenance, "x86_64", {"avutil": 1, "swresample": 1})
        receipt["smoke"]["load_alignments"] = original_alignment
        receipt["files"]["lib/libavutil.a"] = "0" * 64
        with self.assertRaisesRegex(ValueError, "actual AAR bytes"):
            candidate.normal_abi_receipt(archive, provenance, "x86_64", {"avutil": 1, "swresample": 1})

    def test_normal_inventory_rejects_extra_prefab_modules_and_archives(self):
        for name, message in (
                ("prefab/modules/avcodec/module.json", "Unexpected normal Prefab module"),
                ("META-INF/extra.a", "Unexpected JNI/classes/DEX or other-ABI entry")):
            provenance = {"spec": candidate.NORMAL_SPEC, "build_repository": candidate.BUILD_REPOSITORY,
                          "abis": {abi: {} for abi in candidate.NORMAL_METADATA["abis"]},
                          "build_commit": "a" * 40,
                          "files": {entry: hashlib.sha256(b"fixture").hexdigest()
                                    for entry in (name, "META-INF/redrain-swr.json")}}
            class FixtureArchive:
                def read(self, entry):
                    return json.dumps(provenance).encode() if entry == "META-INF/provenance.json" else b"fixture"

                def infolist(self):
                    return [None, None, None]
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, message):
                candidate.validate_metadata(FixtureArchive(),
                                            {"META-INF/provenance.json", "META-INF/redrain-swr.json", name},
                                            contract="release-candidate")

    def test_extraction_is_explicit_and_never_overwrites_existing_outputs(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory)
            aar = path / "candidate.aar"
            with zipfile.ZipFile(aar, "w") as archive:
                archive.writestr("prefab/module.json", b"{}")
            with zipfile.ZipFile(aar) as archive:
                entries = candidate.zip_inventory(archive)
                destination = path / "controlled-candidate"
                candidate.extract_checked(archive, entries, destination)
                self.assertEqual(b"{}", (destination / "prefab" / "module.json").read_bytes())
                with self.assertRaisesRegex(ValueError, "already exist"):
                    candidate.extract_checked(archive, entries, destination)
                with self.assertRaisesRegex(ValueError, "inventory changed"):
                    candidate.extract_checked(archive, {}, path / "other")
                self.assertFalse((path / "other").exists())

    def test_private_preparation_wraps_real_prefab_consumer_without_rewriting_sources(self):
        cmake = consumer_cmake_fixture()
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source, output = root / "frozen", root / "private"
            cpp = source / "app" / "src" / "main" / "cpp"
            cpp.mkdir(parents=True)
            (cpp / "CMakeLists.txt").write_bytes(cmake)
            (cpp / "resampler_jni.cpp").write_bytes(b"exact JNI")
            excluded = source / "private.kt"
            excluded.write_bytes(b"excluded fixture, never copied")
            shipping = source / "app" / "build.gradle.kts"
            shipping.write_text(
                'packageVerifier.set(rootProject.layout.projectDirectory.file("tools/verify-native-candidate.py"))\n')
            with patch.object(prepare, "CMAKE_SHA256", hashlib.sha256(cmake).hexdigest()), \
                    patch.object(prepare, "source_paths", return_value=[
                        "app/src/main/cpp/CMakeLists.txt", "app/src/main/cpp/resampler_jni.cpp",
                        "app/build.gradle.kts"]):
                prepare.prepare(source, output)
            self.assertEqual(b"exact JNI", (output / "source" / "app" / "src" / "main" /
                                            "cpp" / "resampler_jni.cpp").read_bytes())
            self.assertEqual(shipping.read_bytes(), (output / "source" / "app" / "build.gradle.kts").read_bytes())
            self.assertFalse((output / "source" / "private.kt").exists())
            verifier = output / "source" / "tools" / "verify-native-candidate.py"
            metadata = json.loads((output / "preparation.json").read_text())
            expected_verifier_hash = metadata["inputs"]["tools/verify-native-candidate.py"]
            self.assertTrue(verifier.is_file())
            self.assertEqual(expected_verifier_hash, hashlib.sha256(verifier.read_bytes()).hexdigest())
            self.assertIn("tools/verify-native-candidate.py",
                          (output / "source" / "app" / "build.gradle.kts").read_text())
            init = (output / "controlled-native.init.gradle").read_text()
            self.assertIn('preparation.inputs["tools/verify-native-candidate.py"]', init)
            self.assertIn("preparedVerifierHash != verifierHash", init)
            overlay = (output / "CMakeLists.txt").read_text()
            self.assertNotIn("ExternalProject", overlay)
            self.assertIn('add_subdirectory("${REDRAIN_PRIVATE_CPP}" production)', overlay)
            self.assertIn("find_package(redrain_ffmpeg CONFIG REQUIRED)",
                          (output / "source" / "app" / "src" / "main" / "cpp" /
                           "CMakeLists.txt").read_text())
            self.assertEqual(cmake, (cpp / "CMakeLists.txt").read_bytes())
            with self.assertRaisesRegex(ValueError, "fresh private output"):
                prepare.prepare(source, output)

    def test_private_preparation_accepts_only_prefab_cmake_contract(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            cpp = root / "source" / "app" / "src" / "main" / "cpp"
            cpp.mkdir(parents=True)
            (cpp / "CMakeLists.txt").write_bytes(
                consumer_cmake_fixture().replace(b"find_package(redrain_ffmpeg CONFIG REQUIRED)",
                                                  b"include(ExternalProject)"))
            output = root / "private"
            with patch.object(prepare, "source_paths", return_value=["app/src/main/cpp/CMakeLists.txt"]):
                with self.assertRaisesRegex(ValueError, "CMake input changed"):
                    prepare.prepare(root / "source", output)
            self.assertFalse(output.exists())

    def test_private_preparation_rejects_an_unreviewed_snapshot_verifier(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / "frozen"
            cpp = source / "app" / "src" / "main" / "cpp"
            cpp.mkdir(parents=True)
            (cpp / "CMakeLists.txt").write_bytes(consumer_cmake_fixture())
            tools = source / "tools"
            tools.mkdir()
            (tools / "verify-native-candidate.py").write_bytes(b"not the reviewed verifier")
            output = root / "private"
            with patch.object(prepare, "CMAKE_SHA256", hashlib.sha256(
                    consumer_cmake_fixture()).hexdigest()), patch.object(
                    prepare, "source_paths", return_value=["app/src/main/cpp/CMakeLists.txt"]):
                with self.assertRaisesRegex(ValueError, "Frozen package verifier differs"):
                    prepare.prepare(source, output)
            self.assertFalse(output.exists())

    def test_private_preparation_binds_unpublished_three_abi_report(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source, verified = root / "frozen", root / "verified"
            cpp = source / "app" / "src" / "main" / "cpp"
            cpp.mkdir(parents=True)
            (cpp / "CMakeLists.txt").write_bytes(consumer_cmake_fixture())
            (verified / "payload" / "prefab").mkdir(parents=True)
            payload = verified / "payload" / "prefab" / "prefab.json"
            payload.write_bytes(b'{"schema_version":2}')
            aar = verified / "candidate.aar"
            aar.write_bytes(b"exact reviewed AAR")
            aar_sha = hashlib.sha256(aar.read_bytes()).hexdigest()
            (verified / "candidate.sha256").write_bytes((aar_sha + "\n").encode("ascii"))
            verifier_sha = hashlib.sha256(
                Path(__file__).with_name("verify-native-candidate.py").read_bytes()).hexdigest()
            payload_sha = hashlib.sha256(payload.read_bytes()).hexdigest()
            report = verification_report(candidate.NORMAL_METADATA, False)
            report["aar_sha256"] = aar_sha
            report["inputs"] = {"prefab/prefab.json": payload_sha}
            report["verifier_sha256"] = verifier_sha
            report_bytes = (json.dumps(report, indent=2, sort_keys=True) + "\n").encode()
            (verified / "candidate-verification.json").write_bytes(report_bytes)
            output = root / "private-release-candidate"
            with patch.object(prepare, "CMAKE_SHA256", hashlib.sha256(
                    consumer_cmake_fixture()).hexdigest()), patch.object(
                    prepare, "source_paths", return_value=["app/src/main/cpp/CMakeLists.txt"]):
                prepare.prepare(source, output, verified_candidate=verified, candidate_sha256=aar_sha)
            metadata = json.loads((output / "preparation.json").read_text())
            self.assertEqual("release-candidate", metadata["candidate_contract"])
            self.assertFalse(metadata["published"])
            self.assertEqual(candidate.NORMAL_METADATA["abis"], metadata["abis"])
            self.assertEqual(aar.read_bytes(), (output / "candidate.aar").read_bytes())
            self.assertEqual(report_bytes, (output / "candidate-verification.json").read_bytes())


if __name__ == "__main__":
    unittest.main()
