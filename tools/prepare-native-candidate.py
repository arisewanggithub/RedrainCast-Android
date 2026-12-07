#!/usr/bin/env python3
"""Prepare private three-ABI consumer sources; never build or approve a candidate."""
import argparse
import hashlib
import importlib.util
import json
from pathlib import Path
import re
import subprocess
import sys
import tempfile

RESTRICTED = {"ThreeSocketReceiverTest.kt",
              "TEST-org.screencopy.receiver.net.ThreeSocketReceiverTest.xml"}
CMAKE_SHA256 = "e22248b6cb09d9640d1e461afc3218775b57c842f683e8aa1d02f5d782299ee0"
OWN_TOOLS = ("verify-native-candidate.py", "native-candidate-test.py",
             "native-candidate-README.md", "controlled-native.init.gradle",
             "prepare-native-candidate.py")
GENERATED_DIRECTORIES = ("build", ".cxx", "bin", "obj", ".gradle", ".kotlin", ".idea")
sys.dont_write_bytecode = True


def digest(data):
    return hashlib.sha256(data).hexdigest()


def reviewed_consumer_cmake(data):
    cmake = data.decode("utf-8").replace("\r\n", "\n")
    required = (
        "find_package(redrain_ffmpeg CONFIG REQUIRED)",
        "add_library(screencopy_resampler SHARED resampler_jni.cpp)",
        "target_link_libraries(screencopy_resampler PRIVATE redrain_ffmpeg::swresample)",
        'target_link_options(screencopy_resampler PRIVATE "-Wl,-z,max-page-size=16384"',
    )
    if any(cmake.count(fragment) != 1 for fragment in required):
        raise ValueError("Production CMake is not the reviewed Prefab/JNI consumer")
    if re.search(r"ExternalProject|redrain_ffmpeg_source|build-ffmpeg", cmake, re.IGNORECASE):
        raise ValueError("Production CMake unexpectedly builds FFmpeg from source")


def source_paths(repository):
    exclusions = [":(exclude,glob)**/" + name for name in sorted(RESTRICTED)]
    exclusions += [":(exclude)tools/" + name for name in OWN_TOOLS]
    exclusions.append(":(exclude)tools/__pycache__")
    exclusions += [":(exclude,glob,icase)**/" + name + "/**"
                   for name in GENERATED_DIRECTORIES]
    exclusions += [":(exclude,glob,icase)build-*/**",
                   ":(exclude,glob,icase)app/build-*/**"]
    data = subprocess.check_output(
        ["git", "-C", str(repository), "ls-files", "--cached", "--others", "--exclude-standard",
         "-z", "--", ".", *exclusions])
    paths = sorted(set(data.decode("utf-8").rstrip("\x00").split("\x00")))
    if not paths or paths == [""]:
        raise ValueError("Empty provider-excluded source inventory")
    for name in paths:
        path = Path(name)
        if path.is_absolute() or ".." in path.parts or any(p in RESTRICTED for p in path.parts):
            raise ValueError("Unsafe or restricted provider inventory entry")
    return paths


def prepare(source, output, inventory_repo=None, expected_file_count=None,
            verified_candidate=None, candidate_sha256=None):
    source, output = source.resolve(), output.resolve()
    if output.exists() or output == source or source in output.parents or output in source.parents:
        raise ValueError("Use a fresh private output outside the source tree")
    paths = source_paths(inventory_repo or source)
    if expected_file_count is not None and len(paths) != expected_file_count:
        raise ValueError(f"Reviewed inventory count changed: expected {expected_file_count}, got {len(paths)}")
    verifier_path = Path(__file__).with_name("verify-native-candidate.py")
    verifier_bytes = verifier_path.read_bytes()
    verifier_sha = digest(verifier_bytes)
    verifier_relative = "tools/verify-native-candidate.py"
    source_verifier = source / verifier_relative
    if source_verifier.is_symlink() or source_verifier.parent.is_symlink():
        raise ValueError("Frozen package verifier symlink requires explicit review")
    if source_verifier.exists() and digest(source_verifier.read_bytes()) != verifier_sha:
        raise ValueError("Frozen package verifier differs from the reviewed verifier")
    if any(name.replace("\\", "/").casefold() == verifier_relative.casefold() for name in paths):
        raise ValueError("Package verifier must remain outside the provider inventory")
    verified_inputs = {}
    report, contract = None, None
    if verified_candidate is not None:
        spec = importlib.util.spec_from_file_location(
            "candidate", Path(__file__).with_name("verify-native-candidate.py"))
        checker = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(checker)
        report_bytes = (verified_candidate / "candidate-verification.json").read_bytes()
        report = checker.unique_json(report_bytes)
        contract = checker.verification_contract(report)
        if report["verifier_sha256"] != verifier_sha:
            raise ValueError("Verified candidate report must bind the current reviewed verifier")
        checker.check_digest(verified_candidate / "candidate.aar", candidate_sha256)
        if report["aar_sha256"] != candidate_sha256:
            raise ValueError("Verified candidate report/checksum identity mismatch")
        verified_inputs = {"candidate.aar": candidate_sha256,
                           "candidate-verification.json": digest(report_bytes),
                           "candidate.sha256": digest((candidate_sha256 + "\n").encode("ascii"))}
        for name, expected_hash in report["inputs"].items():
            checker.safe_member(name)
            checker.check_digest(verified_candidate / "payload" / name, expected_hash)
            verified_inputs["payload/" + name] = expected_hash
    cmake_path = source / "app" / "src" / "main" / "cpp" / "CMakeLists.txt"
    cmake_bytes = cmake_path.read_bytes()
    if digest(cmake_bytes) != CMAKE_SHA256:
        raise ValueError("Reviewed production Prefab CMake input changed; review before preparing")
    reviewed_consumer_cmake(cmake_bytes)
    overlay = (
        "cmake_minimum_required(VERSION 3.22.1)\n"
        'set(REDRAIN_PRIVATE_CPP "${CMAKE_CURRENT_LIST_DIR}/source/app/src/main/cpp")\n'
        'if(NOT EXISTS "${REDRAIN_PRIVATE_CPP}/CMakeLists.txt")\n'
        '    message(FATAL_ERROR "Private production CMake input is missing")\n'
        "endif()\n"
        'add_subdirectory("${REDRAIN_PRIVATE_CPP}" production)\n'
    )
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".candidate-preparation-", dir=output.parent) as temporary:
        root = Path(temporary) / "prepared"
        snapshot = root / "source"
        snapshot.mkdir(parents=True)
        inputs = {}
        for name in paths:
            relative = Path(name)
            original = source / relative
            if original.is_symlink() or any(parent.is_symlink() for parent in original.parents
                                           if parent != source and source in parent.parents):
                raise ValueError("Snapshot source symlink requires explicit review")
            data = original.read_bytes()
            destination = snapshot / relative
            destination.parent.mkdir(parents=True, exist_ok=True)
            destination.write_bytes(data)
            inputs[relative.as_posix()] = digest(data)
        verifier_destination = snapshot / verifier_relative
        verifier_destination.parent.mkdir(parents=True, exist_ok=True)
        verifier_destination.write_bytes(verifier_bytes)
        inputs[verifier_relative] = verifier_sha
        (root / "CMakeLists.txt").write_bytes(overlay.encode("utf-8"))
        init = Path(__file__).with_name("controlled-native.init.gradle").read_bytes()
        (root / "controlled-native.init.gradle").write_bytes(init)
        for name, expected_hash in verified_inputs.items():
            data = (verified_candidate / name).read_bytes()
            if digest(data) != expected_hash:
                raise ValueError("Verified candidate input changed during preparation: " + name)
            destination = root / name
            destination.parent.mkdir(parents=True, exist_ok=True)
            destination.write_bytes(data)
        metadata = {"format": 1, "source_root": str(source),
                    "snapshot_root": str(output / "source"), "inputs": inputs,
                    "overlay_sha256": digest(overlay.encode("utf-8")),
                    "init_sha256": digest(init),
                    "candidate_sha256": candidate_sha256,
                    "candidate_contract": contract if verified_candidate is not None else None,
                    "verification_sha256": verified_inputs.get("candidate-verification.json"),
                    "preparer_sha256": digest(Path(__file__).read_bytes()),
                    "verifier_sha256": verifier_sha,
                    "published": report["published"] if verified_candidate is not None else None,
                    "abis": report["abis"] if verified_candidate is not None else
                            ["arm64-v8a", "armeabi-v7a", "x86_64"]}
        (root / "preparation.json").write_text(json.dumps(metadata, indent=2, sort_keys=True) + "\n",
                                              encoding="utf-8")
        if output.exists():
            raise ValueError("Private output appeared during preparation")
        root.rename(output)
    print("Private three-ABI preparation only; no candidate approved or build executed: " + str(output))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", required=True, type=Path, help="Reviewed frozen source snapshot")
    parser.add_argument("--output", required=True, type=Path, help="Fresh private output")
    parser.add_argument("--inventory-repo", type=Path,
                        help="Git provider for an otherwise non-Git frozen source snapshot")
    parser.add_argument("--expected-file-count", type=int, required=True)
    parser.add_argument("--verified-candidate", required=True, type=Path)
    parser.add_argument("--candidate-sha256", required=True)
    args = parser.parse_args()
    prepare(args.source, args.output, args.inventory_repo, args.expected_file_count,
            args.verified_candidate, args.candidate_sha256)
