#!/usr/bin/env python3
"""Offline checks for pinned historical standard packages and private native candidates."""
import argparse
import hashlib
import importlib.util
import json
from pathlib import Path, PurePosixPath
import re
import shutil
import stat
import struct
import subprocess
import sys
import tempfile
import zipfile

ABIS = {"arm64-v8a": (2, 183), "armeabi-v7a": (1, 40), "x86_64": (2, 62)}
MAX_TOTAL = 512 * 1024 * 1024
MAX_MEMBERS = 10000
NORMAL_METADATA = {
    "source_version": "7.1.3",
    "source_sha256": "f0bf043299db9e3caacb435a712fc541fbb07df613c4b893e8b77e67baf3adbe",
    "required_functions": ["swr_convert", "swr_get_delay", "swr_set_compensation"],
    "abis": ["arm64-v8a", "armeabi-v7a", "x86_64"], "api": 30,
    "ndk": "27.2.12479018", "publication": "release-candidate",
    "validation_scope": "all-three-abi-producer-whole-archive-link-only",
}
MODULES = ("swresample", "avutil")
BUILD_REPOSITORY = "https://github.com/arisewanggithub/RedrainCast-Native"
UPSTREAM_SOURCE_SHA256 = {
    "resample.c": "58a342e68ad69945ff8d496b4d11a7471063d198ea287f09bb03fb0f368c61ec",
    "resample.h": "0000d8e4eb1fc63e389f5351d2c33c723f2427e8aeb5d9485704be7ce0c8e375",
    "resample_template.c": "f11125dc316119cc5a7ab9654c07cc816885f92f848378e3e3401a1332ec9d42",
    "swresample.c": "160d55af438c5232de2912eb43f0cb643898ddd93ae63ccfda49ddf2b2613aec",
    "swresample_internal.h": "c4d7842c85a997ece1d5f804a5c5fa5bb5b15ba2e6c12d3e32d57bb6601f0b09",
}
NORMAL_SPEC = {
    "abis": {
        "arm64-v8a": {"arch": "aarch64", "machine": 183, "triple": "aarch64-linux-android"},
        "armeabi-v7a": {"arch": "arm", "machine": 40, "triple": "armv7a-linux-androideabi"},
        "x86_64": {"arch": "x86_64", "machine": 62, "triple": "x86_64-linux-android"},
    },
    "api": 30, "artifact": "ffmpeg-pcm-android",
    "configure_flags": [
        "--target-os=android", "--enable-cross-compile", "--disable-everything",
        "--disable-autodetect", "--disable-iconv", "--disable-programs", "--disable-doc",
        "--disable-network", "--disable-avcodec", "--disable-avformat", "--disable-avdevice",
        "--disable-avfilter", "--disable-swscale", "--disable-postproc", "--enable-swresample",
        "--enable-avutil", "--disable-gpl", "--disable-nonfree", "--disable-version3",
        "--disable-shared", "--enable-static", "--enable-pic", "--disable-asm", "--disable-debug",
    ],
    "extra_cflags": "-O2 -fPIC -ffunction-sections -fdata-sections",
    "ndk": NORMAL_METADATA["ndk"], "prefab_name": "redrain_ffmpeg", "prefab_version": "7.1.3.5",
    "publication": NORMAL_METADATA["publication"], "source_date_epoch": 1767225600,
    "source_sha256": NORMAL_METADATA["source_sha256"],
    "source_url": "https://ffmpeg.org/releases/ffmpeg-7.1.3.tar.xz", "source_version": "7.1.3",
    "tag": "redraincast-ffmpeg-7.1.3-r5",
    "validation_scope": NORMAL_METADATA["validation_scope"], "version": "7.1.3-r5",
}
HISTORICAL_AAR_SHA256 = "dc78b2082dc406030cd985381baede6456dee266e5f0daa69281bf02afc05750"
HISTORICAL_SPEC = {key: value for key, value in NORMAL_SPEC.items()
                   if key not in ("publication", "validation_scope")}
HISTORICAL_SPEC.update(prefab_version="7.1.3.3", tag="redraincast-ffmpeg-7.1.3-r3", version="7.1.3-r3")
HISTORICAL_LICENSES = {
    "META-INF/NOTICE": "230a7ef1b916e7f08436484ebc9512d6238f079c8f14bb95d323cd6b63873b96",
    "META-INF/licenses/COPYING.LGPLv2.1": "b634ab5640e258563c536e658cad87080553df6f34f62269a21d554844e58bfe",
    "META-INF/licenses/CREDITS": "28ecc96d495fa5ad48c76739a8f8d2c8980548d7a171585a6eb3f27a9ac8e4a2",
    "META-INF/licenses/LICENSE.md": "cb48bf09a11f5fb576cddb0431c8f5ed0a60157a9ec942adffc13907cbe083f2",
}


def digest(path):
    value = hashlib.sha256()
    with Path(path).open("rb") as stream:
        for block in iter(lambda: stream.read(65536), b""):
            value.update(block)
    return value.hexdigest()


def check_digest(path, expected):
    if not isinstance(expected, str) or not re.fullmatch(r"[0-9a-f]{64}", expected):
        raise ValueError("Expected an explicitly reviewed lowercase SHA-256")
    actual = digest(path)
    if actual != expected:
        raise ValueError(f"SHA-256 mismatch: expected {expected}, got {actual}")
    return actual


def unique_json(data):
    def pairs(values):
        result = {}
        for key, value in values:
            if key in result:
                raise ValueError("Duplicate JSON field: " + key)
            result[key] = value
        return result
    def invalid_constant(value):
        raise ValueError("Nonfinite JSON value: " + value)
    return json.loads(data, object_pairs_hook=pairs, parse_constant=invalid_constant)


def safe_member(name):
    if not isinstance(name, str) or not name or "\\" in name or "\x00" in name:
        raise ValueError("Unsafe ZIP member name")
    parts = (name[:-1] if name.endswith("/") else name).split("/")
    if (name.startswith("/") or any(p in ("", ".", "..") for p in parts) or
            any(re.search(r'[<>:"|?*\x00-\x1f]', p) or p.endswith((".", " ")) or
                re.fullmatch(r"(?i)(?:con|prn|aux|nul|com[1-9]|lpt[1-9])(?:\..*)?", p)
                for p in parts)):
        raise ValueError("Unsafe ZIP member: " + name)
    return PurePosixPath(*parts)


def zip_inventory(archive):
    entries = archive.infolist()
    if not entries or len(entries) > MAX_MEMBERS:
        raise ValueError("Empty or excessive ZIP inventory")
    seen, files, total = set(), set(), 0
    for entry in entries:
        safe_member(entry.orig_filename)
        if entry.orig_filename != entry.filename:
            raise ValueError("ZIP member name was normalized: " + entry.orig_filename)
        path = safe_member(entry.filename)
        key = str(path).casefold()
        mode = entry.external_attr >> 16
        kind = stat.S_IFMT(mode)
        if (key in seen or entry.flag_bits & 1 or
                kind not in (0, stat.S_IFREG, stat.S_IFDIR) or
                (kind == stat.S_IFDIR and not entry.is_dir()) or
                (kind == stat.S_IFREG and entry.is_dir())):
            raise ValueError("Duplicate, encrypted or nonregular ZIP member: " + entry.filename)
        seen.add(key)
        if not entry.is_dir():
            files.add(key)
        total += entry.file_size
        if total > MAX_TOTAL:
            raise ValueError("ZIP uncompressed size limit exceeded")
    for entry in entries:
        path = safe_member(entry.filename)
        if any(str(parent).casefold() in files for parent in path.parents if str(parent) != "."):
            raise ValueError("ZIP file/directory collision: " + entry.filename)
    return {entry.filename: entry for entry in entries if not entry.is_dir()}


def elf_object(data, abi):
    if abi not in ABIS:
        raise ValueError("Unsupported ABI: " + abi)
    elf_class, machine = ABIS[abi]
    minimum = 64 if elf_class == 2 else 52
    if (len(data) < minimum or data[:4] != b"\x7fELF" or
            data[4:7] != bytes((elf_class, 1, 1)) or
            struct.unpack_from("<HHI", data, 16) != (1, machine, 1)):
        raise ValueError("Expected little-endian relocatable ELF for " + abi)


def archive_objects(data, abi):
    if not data.startswith(b"!<arch>\n"):
        raise ValueError("Expected a normal static archive (thin archives forbidden)")
    offset, count, long_names = 8, 0, None
    while offset < len(data):
        header = data[offset:offset + 60]
        if len(header) != 60 or header[58:60] != b"`\n":
            raise ValueError("Malformed static archive header")
        try:
            name = header[:16].decode("ascii").strip()
            size_text = header[48:58].decode("ascii").strip()
        except UnicodeDecodeError as error:
            raise ValueError("Non-ASCII static archive header") from error
        if not re.fullmatch(r"[0-9]+", size_text):
            raise ValueError("Invalid static archive member size")
        size = int(size_text)
        start, end = offset + 60, offset + 60 + size
        if end > len(data):
            raise ValueError("Truncated static archive member")
        body = data[start:end]
        if name == "//":
            if long_names is not None:
                raise ValueError("Duplicate archive name table")
            long_names = body
        elif name not in ("/", "/SYM64/", "__.SYMDEF", "__.SYMDEF SORTED"):
            if name.startswith("#1/"):
                if not name[3:].isdigit() or int(name[3:]) > len(body):
                    raise ValueError("Invalid BSD archive name")
                body = body[int(name[3:]):]
            elif name.startswith("/"):
                if not name[1:].isdigit() or long_names is None or int(name[1:]) >= len(long_names):
                    raise ValueError("Invalid GNU archive name reference")
            elif not name or not name.endswith("/"):
                raise ValueError("Unsupported static archive member name")
            elf_object(body, abi)
            count += 1
        offset = end + size % 2
        if size % 2 and (end >= len(data) or data[end:end + 1] != b"\n"):
            raise ValueError("Invalid static archive padding")
    if offset != len(data) or not count:
        raise ValueError("Empty or malformed static archive")
    return count


def require_global_functions(output):
    functions = re.findall(
        r"^\s*\d+:\s+\S+\s+\d+\s+FUNC\s+GLOBAL\s+\S+\s+\d+\s+(\S+)\s*$", output, re.M)
    missing = [name for name in NORMAL_METADATA["required_functions"] if functions.count(name) != 1]
    if missing:
        raise ValueError("Expected one defined ELF GLOBAL FUNC for each standard SWR function: " + ", ".join(missing))
    if re.search(r"\s+(?:GLOBAL|WEAK)\s+\S+\s+\d+\s+redrain_swr_\S+\s*$", output, re.M):
        raise ValueError("Retired custom SWR exports in standard package")


def module_base(module, abi="x86_64"):
    return "prefab/modules/" + module + "/libs/android." + abi + "/"


def exact_json(actual, expected, label):
    if json.dumps(actual, sort_keys=True) != json.dumps(expected, sort_keys=True):
        raise ValueError("Reviewed " + label + " contract mismatch")


def package_metadata(contract):
    if contract == "historical-standard":
        return {key: NORMAL_METADATA[key] for key in
                ("source_version", "source_sha256", "required_functions", "abis", "api", "ndk")}
    if contract != "release-candidate":
        raise ValueError("Unsupported native package contract: " + contract)
    return NORMAL_METADATA


def verification_contract(report):
    expected_keys = {"format", "aar_sha256", "abis", "compatible", "published", "inputs",
                     "metadata", "provenance_sha256", "verifier_sha256", "checks",
                     "consumer_link", "assembly", "lint", "runtime"}
    if (not isinstance(report, dict) or set(report) != expected_keys or
            type(report["format"]) is not int or report["format"] != 1):
        raise ValueError("Exact native package verification report required")
    if (report["compatible"] is not True or not isinstance(report["inputs"], dict) or
            not report["inputs"] or
            json.dumps(report["checks"]) !=
            json.dumps(["pinned-package/standard-headers-and-licenses", "all-file-hashes",
                        "every-object-ELF-machine", "defined-standard-SWR3/no-custom-exports"]) or
            any(report[key] != "NOT RUN" for key in ("consumer_link", "assembly", "lint", "runtime"))):
        raise ValueError("Package report must contain only completed verifier checks, not consumer claims")
    expected_inputs = package_metadata("historical-standard")
    if (report["published"] is True and
            json.dumps(report["abis"]) == json.dumps(NORMAL_METADATA["abis"]) and
            json.dumps(report["metadata"], sort_keys=True) == json.dumps(expected_inputs, sort_keys=True)):
        contract = "historical-standard"
    elif (report["published"] is False and
          json.dumps(report["abis"]) == json.dumps(NORMAL_METADATA["abis"]) and
          json.dumps(report["metadata"], sort_keys=True) == json.dumps(NORMAL_METADATA, sort_keys=True)):
        contract = "release-candidate"
    else:
        raise ValueError("Package report ABI/publication/metadata identity mismatch")
    for name, value in report["inputs"].items():
        safe_member(name)
        if not isinstance(value, str) or not re.fullmatch(r"[0-9a-f]{64}", value):
            raise ValueError("Invalid verified package input hash: " + name)
    if not isinstance(report["aar_sha256"], str) or not re.fullmatch(r"[0-9a-f]{64}", report["aar_sha256"]):
        raise ValueError("Invalid verified AAR checksum identity")
    if contract == "historical-standard" and report["aar_sha256"] != HISTORICAL_AAR_SHA256:
        raise ValueError("Published historical report must bind the exact immutable r3 AAR")
    if not isinstance(report["verifier_sha256"], str) or not re.fullmatch(
            r"[0-9a-f]{64}", report["verifier_sha256"]):
        raise ValueError("Invalid package verifier identity")
    if (report["provenance_sha256"] is not None and
            (not isinstance(report["provenance_sha256"], str) or
             not re.fullmatch(r"[0-9a-f]{64}", report["provenance_sha256"]))):
        raise ValueError("Invalid package sidecar provenance identity")
    return contract


def canonical_sha(value):
    return hashlib.sha256(json.dumps(value, sort_keys=True, separators=(",", ":")).encode()).hexdigest()


def source_identity(source):
    keys = {"repository", "base_commit", "dirty_scope", "base_commit_contains_dirty_changes",
            "files", "source_input_key"}
    if not isinstance(source, dict) or set(source) != keys:
        raise ValueError("Exact local dirty-source inventory is required")
    exact_json(source["repository"], BUILD_REPOSITORY, "local source repository")
    if not isinstance(source["base_commit"], str) or not re.fullmatch(r"[0-9a-f]{40}", source["base_commit"]):
        raise ValueError("Local provenance requires its genuine base commit")
    if type(source["base_commit_contains_dirty_changes"]) is not bool:
        raise ValueError("Source commit containment must be an actual boolean")
    files = source["files"]
    if not isinstance(files, dict) or not files:
        raise ValueError("Local source input inventory must be nonempty")
    for name, sha in files.items():
        safe_member(name)
        if not isinstance(sha, str) or not re.fullmatch(r"[0-9a-f]{64}", sha):
            raise ValueError("Invalid local source input SHA-256: " + name)
    if not isinstance(source["dirty_scope"], list):
        raise ValueError("Local source dirty scope must be explicit")
    for entry in source["dirty_scope"]:
        if not isinstance(entry, dict) or set(entry) != {"status", "path"}:
            raise ValueError("Dirty scope requires exact status/path entries")
        if not isinstance(entry["status"], str) or not entry["status"].strip():
            raise ValueError("Dirty source status must be explicit")
        safe_member(entry["path"])
    if source["dirty_scope"] and source["base_commit_contains_dirty_changes"]:
        raise ValueError("Dirty source inputs cannot be contained in the old base commit")
    exact_json(source["source_input_key"], canonical_sha(files), "local source input key")


def normal_provenance(provenance):
    clean = {"spec", "build_repository", "abis", "build_commit", "files"}
    if not isinstance(provenance, dict) or set(provenance) != clean:
        raise ValueError("Canonical candidate requires exact clean producer commit provenance")
    exact_json(provenance["build_repository"], BUILD_REPOSITORY, "producer repository")
    exact_json(provenance["spec"], NORMAL_SPEC, "canonical standard r5 SPEC")
    if not isinstance(provenance["abis"], dict) or set(provenance["abis"]) != set(NORMAL_METADATA["abis"]):
        raise ValueError("Normal provenance requires all three ABI receipts")
    if not isinstance(provenance["build_commit"], str) or not re.fullmatch(r"[0-9a-f]{40}", provenance["build_commit"]):
        raise ValueError("Clean producer provenance requires an exact build commit")


def historical_files(archive, provenance):
    if not isinstance(provenance, dict) or set(provenance) != {"spec", "build_repository", "build_commit", "abis"}:
        raise ValueError("Expected the actual historical r3 provenance")
    exact_json(provenance["build_repository"], BUILD_REPOSITORY, "historical producer repository")
    exact_json(provenance["build_commit"], "1ae010e9981ea091100e8c520bec1c0e212962c2", "historical producer commit")
    exact_json(provenance["spec"], HISTORICAL_SPEC, "historical standard r3 SPEC")
    if not isinstance(provenance["abis"], dict) or set(provenance["abis"]) != set(ABIS):
        raise ValueError("Historical package requires all three ABIs")
    files = {}
    for abi, receipt in provenance["abis"].items():
        for key, expected in {"abi": abi, "api": 30, "ndk": NORMAL_METADATA["ndk"],
                              "stl": "none", "static": True, "elf_machine": ABIS[abi][1],
                              "spec": HISTORICAL_SPEC}.items():
            exact_json(receipt[key], expected, abi + " historical " + key)
        smoke = receipt["smoke"]
        if (smoke.get("whole_archive") is not True or smoke.get("no_undefined") is not True or
                not smoke.get("load_alignments") or
                any(type(value) is not int or value < 16384 for value in smoke["load_alignments"])):
            raise ValueError("Historical whole-archive/16 KiB link evidence missing: " + abi)
        inventory = receipt["files"]
        if not isinstance(inventory, dict) or not inventory:
            raise ValueError("Historical ABI file map missing: " + abi)
        for name, sha in inventory.items():
            safe_member(name)
            if name.startswith("include/libavutil/"):
                target = module_base("avutil", abi) + name
            elif name.startswith("include/libswresample/"):
                target = module_base("swresample", abi) + name
            elif name in ("lib/libavutil.a", "lib/libswresample.a"):
                module = "avutil" if name == "lib/libavutil.a" else "swresample"
                target = module_base(module, abi) + PurePosixPath(name).name
            elif name in ("config/config.h", "config/config_components.h", "config/config.mak"):
                target = "META-INF/build/" + abi + "/" + PurePosixPath(name).name
            elif name.startswith("licenses/"):
                target = "META-INF/" + name
            else:
                raise ValueError("Unexpected historical ABI file: " + name)
            if target in files and files[target] != sha:
                raise ValueError("Historical shared file hashes disagree: " + target)
            files[target] = sha
    for name, sha in HISTORICAL_LICENSES.items():
        if hashlib.sha256(archive.read(name)).hexdigest() != sha:
            raise ValueError("Historical source/license notice mismatch: " + name)
    return files


def normal_abi_receipt(archive, provenance, abi, object_counts):
    receipt = provenance["abis"][abi]
    keys = {"abi", "api", "ndk", "stl", "static", "spec", "source_key", "configure_key",
            "host", "work", "helper_inputs", "toolchain", "configure_arguments", "config_files",
            "upstream_source_inputs", "elf_machine", "compiler", "smoke", "object_counts", "files"}
    if not isinstance(receipt, dict) or set(receipt) != keys:
        raise ValueError("Exact nonempty normal ABI source/toolchain/smoke receipt required: " + abi)
    for key, expected in {"abi": abi, "api": 30, "ndk": NORMAL_METADATA["ndk"],
                          "stl": "none", "static": True, "elf_machine": ABIS[abi][1],
                          "spec": provenance["spec"]}.items():
        exact_json(receipt[key], expected, abi + " receipt " + key)
    exact_json(receipt["object_counts"], object_counts, abi + " actual archive object counts")
    if any(type(count) is not int or count <= 0 for count in receipt["object_counts"].values()):
        raise ValueError("Positive actual archive object counts required: " + abi)
    tool_names = {"clang", "ar", "ranlib", "strip", "nm", "readelf", "bash", "make", "ndk_properties"}
    if receipt["host"] == "windows-x86_64":
        tool_names |= {"cxx", "sh", "bash_runtime"}
    elif receipt["host"] == "linux-x86_64":
        tool_names.add("target_cc")
    else:
        raise ValueError("Unsupported recorded producer host: " + str(receipt["host"]))
    if not isinstance(receipt["toolchain"], dict) or set(receipt["toolchain"]) != tool_names:
        raise ValueError("Recorded producer toolchain inventory mismatch: " + abi)
    for entry in receipt["toolchain"].values():
        if (not isinstance(entry, dict) or set(entry) != {"path", "sha256"} or
                not isinstance(entry["path"], str) or
                not re.match(r"(?:[A-Za-z]:[\\/]|/)", entry["path"]) or
                not isinstance(entry["sha256"], str) or
                not re.fullmatch(r"[0-9a-f]{64}", entry["sha256"])):
            raise ValueError("Exact actual producer tool path/hash required: " + abi)
    if (not isinstance(receipt["work"], str) or
            not re.match(r"(?:[A-Za-z]:[\\/]|/)", receipt["work"]) or
            not isinstance(receipt["compiler"], str) or "clang version" not in receipt["compiler"]):
        raise ValueError("Actual work root/compiler identity required: " + abi)
    arguments = receipt["configure_arguments"]
    if not isinstance(arguments, list) or not arguments or not all(isinstance(arg, str) and arg for arg in arguments):
        raise ValueError("Actual configure argv required: " + abi)
    required_flags = {"--target-os=android", "--enable-swresample", "--enable-avutil",
                      "--disable-gpl", "--disable-nonfree", "--disable-version3",
                      "--disable-shared", "--enable-static", "--enable-pic"}
    if not required_flags.issubset(arguments) or not set(provenance["spec"]["configure_flags"]).issubset(arguments):
        raise ValueError("Recorded configure argv violates pinned static/source configuration: " + abi)
    if set(arguments) & {"--enable-gpl", "--enable-nonfree", "--enable-version3", "--enable-shared"}:
        raise ValueError("Recorded configure argv enables forbidden licensing/shared components: " + abi)
    inputs = {"spec": provenance["spec"], "abi": abi, "host": receipt["host"],
              "toolchain": receipt["toolchain"], "configure_arguments": [
                  arg.replace(receipt["work"].replace("\\", "/"), "<work>") for arg in arguments]}
    exact_json(receipt["configure_key"], canonical_sha(inputs), abi + " configure key")
    helpers = receipt["helper_inputs"]
    if not isinstance(helpers, dict) or set(helpers) != {"scripts/build.py", "scripts/build.sh",
                                                       "scripts/common.py", "tests/smoke.c"}:
        raise ValueError("Exact four producer helper inputs required: " + abi)
    source = unique_json(archive.read("META-INF/build/" + abi + "/source-inputs.json"))
    source_identity(source)
    if (source["base_commit"] != provenance["build_commit"] or source["dirty_scope"] or
            source["base_commit_contains_dirty_changes"] is not True):
        raise ValueError("ABI source snapshot must match the clean producer commit: " + abi)
    for name, expected in helpers.items():
        if source["files"].get(name) != expected:
            raise ValueError("Build helper does not match the actual source snapshot: " + name)
    exact_json(receipt["source_key"], canonical_sha({"configure_inputs": inputs, "helpers": helpers}),
               abi + " source key")
    configs = receipt["config_files"]
    if not isinstance(configs, dict) or set(configs) != {"config.h", "config_components.h", "ffbuild/config.mak"}:
        raise ValueError("Exact three configure receipts required: " + abi)
    for name, expected in configs.items():
        entry = "META-INF/build/" + abi + "/" + name.split("/")[-1]
        if provenance["files"].get(entry) != expected:
            raise ValueError("Actual configuration receipt hash mismatch: " + entry)
    exact_json(receipt["upstream_source_inputs"], UPSTREAM_SOURCE_SHA256, abi + " pristine upstream SWR inputs")
    smoke = receipt["smoke"]
    smoke_keys = {"command", "natural_exit_code", "stdout_sha256", "stderr_sha256", "whole_archive",
                  "no_undefined", "load_alignments", "defined_swr_functions", "sha256"}
    if not isinstance(smoke, dict) or set(smoke) != smoke_keys:
        raise ValueError("Actual whole-archive smoke receipt required: " + abi)
    for key, expected in {"natural_exit_code": 0, "whole_archive": True, "no_undefined": True,
                          "defined_swr_functions": NORMAL_METADATA["required_functions"]}.items():
        exact_json(smoke[key], expected, abi + " smoke " + key)
    if (not isinstance(smoke["command"], list) or not smoke["command"] or
            not all(isinstance(arg, str) and arg for arg in smoke["command"]) or
            not {"-shared", "-lm"}.issubset(smoke["command"]) or
            not all(any(arg.replace("\\", "/").endswith("/lib" + module + ".a")
                        for arg in smoke["command"]) for module in MODULES)):
        raise ValueError("Actual whole-archive/no-undefined command required: " + abi)
    linker_flags = {flag for arg in smoke["command"] if arg.startswith("-Wl,")
                    for flag in arg[4:].split(",")}
    if not {"--whole-archive", "--no-undefined", "-z", "max-page-size=16384",
            "common-page-size=16384"}.issubset(linker_flags):
        raise ValueError("Actual whole-archive/no-undefined command required: " + abi)
    for key in ("stdout_sha256", "stderr_sha256", "sha256"):
        if not isinstance(smoke[key], str) or not re.fullmatch(r"[0-9a-f]{64}", smoke[key]):
            raise ValueError("Actual smoke output hashes required: " + abi)
    if (not isinstance(smoke["load_alignments"], list) or not smoke["load_alignments"] or
            any(type(value) is not int or value < 16384 for value in smoke["load_alignments"])):
        raise ValueError("All actual smoke LOAD alignments must be at least 16 KiB: " + abi)
    exact_json(unique_json(archive.read("META-INF/build/" + abi + "/producer-smoke.json")),
               smoke, abi + " embedded smoke receipt")
    stage_files = receipt["files"]
    if not isinstance(stage_files, dict) or not stage_files or "manifest.json" in stage_files:
        raise ValueError("Actual stage file integrity map excluding manifest is required: " + abi)
    bound = set()
    for name, expected in stage_files.items():
        safe_member(name)
        if not isinstance(expected, str) or not re.fullmatch(r"[0-9a-f]{64}", expected):
            raise ValueError("Invalid stage file hash: " + name)
        target = None
        if name in ("lib/libswresample.a", "lib/libavutil.a"):
            module = "swresample" if name.endswith("libswresample.a") else "avutil"
            target = module_base(module, abi) + name.split("/")[-1]
        elif name.startswith(("include/libswresample/", "include/libavutil/")):
            module = name.split("/")[1].removeprefix("lib")
            target = module_base(module, abi) + name
        elif name.startswith("config/"):
            target = "META-INF/build/" + abi + "/" + name.split("/")[-1]
        elif name == "source-inputs.json":
            target = "META-INF/build/" + abi + "/" + name
        elif name.startswith("licenses/"):
            target = "META-INF/" + name
        if target is not None:
            if provenance["files"].get(target) != expected:
                raise ValueError("Stage core file does not match actual AAR bytes: " + name)
            bound.add(name)
    core = {"lib/libswresample.a", "lib/libavutil.a", "source-inputs.json",
            "config/config.h", "config/config_components.h", "config/config.mak",
            "include/libswresample/swresample.h", "include/libavutil/avconfig.h"}
    for module in MODULES:
        base = module_base(module, abi)
        core.update(name.removeprefix(base) for name in provenance["files"]
                    if name.startswith(base + "include/"))
    if not core.issubset(bound):
        raise ValueError("Complete core stage-to-AAR binding required: " + abi)


def validate_metadata(archive, entries, provenance_bytes=None, contract="release-candidate"):
    expected_metadata = package_metadata(contract)
    required = {"META-INF/provenance.json"}
    if not required.issubset(entries):
        raise ValueError("Missing candidate provenance metadata")
    if len(entries) != len(archive.infolist()):
        raise ValueError("Reviewed candidate file inventory mismatch")
    provenance = unique_json(archive.read("META-INF/provenance.json"))
    if provenance_bytes is not None:
        exact_json(provenance, unique_json(provenance_bytes), "embedded/sidecar provenance")
    historical = contract == "historical-standard"
    if historical:
        files = historical_files(archive, provenance)
        roots = {"AndroidManifest.xml", "META-INF/NOTICE", "META-INF/provenance.json", "prefab/prefab.json"}
        roots.update("prefab/modules/" + module + "/module.json" for module in MODULES)
        roots.update(module_base(module, abi) + "abi.json" for module in MODULES for abi in ABIS)
    else:
        normal_provenance(provenance)
        files = provenance["files"]
        roots = {"META-INF/provenance.json"}
    if (not isinstance(files, dict) or
            set(entries) != set(files) | roots):
        raise ValueError("Exact ZIP entry set must match the historical ABI maps or candidate files map")
    allowed_abis = expected_metadata["abis"]
    expected_archives = {module_base(module, abi) + "lib" + module + ".a"
                         for module in MODULES for abi in allowed_abis}
    for name, expected in files.items():
        safe_member(name)
        if not isinstance(expected, str) or not re.fullmatch(r"[0-9a-f]{64}", expected):
            raise ValueError("Invalid provenance file SHA-256: " + name)
        parts = PurePosixPath(name).parts
        if (parts[-1].startswith(("redrain_provenance", "redrain_build_identity")) or
                parts[-1] == "redrain-swr.json" or "ffmpeg-provenance" in parts):
            raise ValueError("Retired custom SWR package entry: " + name)
        if name.startswith("prefab/modules/") and name.split("/")[2] not in MODULES:
            raise ValueError("Unexpected normal Prefab module: " + name)
        if (name.endswith((".so", ".jar", ".dex", ".class")) or
                (name.endswith(".a") and name not in expected_archives) or
                ("android." in name and not any("/android." + abi + "/" in name for abi in allowed_abis))):
            raise ValueError("Unexpected JNI/classes/DEX or other-ABI entry: " + name)
        if hashlib.sha256(archive.read(name)).hexdigest() != expected:
            raise ValueError("Provenance file SHA-256 mismatch: " + name)
    exact_json(unique_json(archive.read("prefab/prefab.json")),
               {"schema_version": 2, "name": "redrain_ffmpeg",
                "version": provenance["spec"]["prefab_version"], "dependencies": []},
               "Prefab root")
    spec = provenance["spec"]
    for key in expected_metadata.keys() - {"abis", "required_functions"}:
        exact_json(spec[key], expected_metadata[key], "source/toolchain " + key)
    if set(spec["abis"]) != set(expected_metadata["abis"]):
        raise ValueError("Producer SPEC ABI set mismatch")
    object_counts = {abi: {} for abi in expected_metadata["abis"]}
    for module in MODULES:
        module_metadata = unique_json(archive.read("prefab/modules/" + module + "/module.json"))
        exact_json(module_metadata,
                   {"export_libraries": [":avutil", "-lm"] if module == "swresample" else ["-lm"]},
                   module + " exports")
        for abi in expected_metadata["abis"]:
            base = module_base(module, abi)
            exact_json(unique_json(archive.read(base + "abi.json")),
                       {"abi": abi, "api": 30, "ndk": 27, "stl": "none", "static": True},
                       module + " Prefab ABI")
            data = archive.read(base + "lib" + module + ".a")
            count = archive_objects(data, abi)
            object_counts[abi][module] = count
    for abi in expected_metadata["abis"]:
        headers = {name for name in files if name.endswith(".h") and
                   any(name.startswith(module_base(module, abi) + "include/") for module in MODULES)}
        if len(headers) != 99:
            raise ValueError("Expected 99 actual installed upstream public headers: " + abi)
        if module_base("avutil", abi) + "include/libavutil/avconfig.h" not in files:
            raise ValueError("Generated ABI-specific avconfig header missing: " + abi)
        for module, name in (("swresample", "swresample.h"), ("avutil", "avutil.h"),
                             ("avutil", "channel_layout.h"), ("avutil", "mem.h"),
                             ("avutil", "ffversion.h")):
            if module_base(module, abi) + "include/lib" + module + "/" + name not in headers:
                raise ValueError("Required standard/generated header missing: " + abi + "/" + name)
        if historical:
            exact_json(provenance["abis"][abi]["object_counts"], object_counts[abi],
                       abi + " historical actual archive object counts")
        else:
            normal_abi_receipt(archive, provenance, abi, object_counts[abi])
    return provenance


def extract_checked(archive, entries, destination):
    destination = Path(destination)
    if destination.exists():
        raise ValueError("Candidate extraction output must not already exist")
    if entries != zip_inventory(archive):
        raise ValueError("Candidate ZIP inventory changed before extraction")
    destination.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".candidate-", dir=destination.parent) as temporary:
        root = Path(temporary) / "payload"
        root.mkdir()
        for name, entry in entries.items():
            target = root.joinpath(*safe_member(name).parts)
            target.parent.mkdir(parents=True, exist_ok=True)
            count = 0
            with archive.open(entry) as source, target.open("xb") as output:
                for block in iter(lambda: source.read(65536), b""):
                    count += len(block)
                    if count > entry.file_size:
                        raise ValueError("ZIP member exceeded declared size: " + name)
                    output.write(block)
            if count != entry.file_size:
                raise ValueError("ZIP member size mismatch: " + name)
        if destination.exists():
            raise ValueError("Candidate extraction output appeared during validation")
        root.rename(destination)


def readelf_tool(args, provenance):
    if args.ndk is not None:
        if args.readelf is not None:
            raise ValueError("Choose the consumer NDK or an explicitly pinned readelf, not both")
        sys.dont_write_bytecode = True
        spec = importlib.util.spec_from_file_location(
            "relink", Path(__file__).with_name("release-relink.py"))
        relink = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(relink)
        host = relink.toolchain(args.ndk.resolve())
        return relink.tool(host, "llvm-readelf")
    if args.readelf is None or not args.readelf.is_absolute() or not args.readelf.is_file():
        raise ValueError("Explicit installed llvm-readelf absolute path or consumer NDK required")
    check_digest(args.readelf, args.readelf_sha256)
    return args.readelf.resolve()


def verify(args):
    output = args.output.resolve() if args.output is not None else None
    if args.verify_only == (output is not None):
        raise ValueError("Choose exactly private output extraction or verify-only")
    if output is not None and output.exists():
        raise ValueError("Private verification output must not already exist")
    expected = args.sha256 if args.sha256_file is None else args.sha256_file.read_text().strip().lower()
    if args.contract == "historical-standard" and expected != HISTORICAL_AAR_SHA256:
        raise ValueError("Historical standard contract requires the exact immutable r3 AAR checksum")
    actual = check_digest(args.aar, expected)
    provenance_bytes = None
    if args.provenance is not None:
        check_digest(args.provenance, args.provenance_sha256)
        provenance_bytes = args.provenance.read_bytes()
    elif args.provenance_sha256 is not None:
        raise ValueError("Provenance digest requires its sidecar")
    with zipfile.ZipFile(args.aar) as archive:
        entries = zip_inventory(archive)
        provenance = validate_metadata(archive, entries, provenance_bytes, args.contract)
        metadata = package_metadata(args.contract)
        readelf = readelf_tool(args, provenance)
        if output is not None:
            output.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(prefix=".candidate-verified-",
                                         dir=output.parent if output is not None else None) as temporary:
            root = Path(temporary) / "verified"
            root.mkdir()
            extract_checked(archive, entries, root / "payload")
            for abi in metadata["abis"]:
                swr = root / "payload" / (module_base("swresample", abi) + "libswresample.a")
                symbols = subprocess.check_output([str(readelf), "--symbols", "--wide", str(swr)],
                                                  text=True, stderr=subprocess.STDOUT)
                require_global_functions(symbols)
            check_digest(args.aar, actual)
            if args.verify_only:
                print("Standard SWR package contract PASS: " + args.contract + "; SHA-256 " + actual +
                      "; consumer readelf SHA-256 " + digest(readelf) + "; no consumer build/runtime claim")
                return
            shutil.copyfile(args.aar, root / "candidate.aar")
            check_digest(root / "candidate.aar", actual)
            (root / "candidate.sha256").write_bytes((actual + "\n").encode("ascii"))
            inputs = {name: hashlib.sha256(archive.read(name)).hexdigest() for name in entries}
            inputs["META-INF/provenance.json"] = hashlib.sha256(
                archive.read("META-INF/provenance.json")).hexdigest()
            report = {"format": 1, "aar_sha256": actual, "abis": metadata["abis"],
                      "compatible": True, "published": args.contract == "historical-standard", "inputs": inputs,
                      "metadata": metadata, "provenance_sha256": args.provenance_sha256,
                      "verifier_sha256": digest(Path(__file__)),
                      "checks": ["pinned-package/standard-headers-and-licenses", "all-file-hashes",
                                 "every-object-ELF-machine", "defined-standard-SWR3/no-custom-exports"],
                      "consumer_link": "NOT RUN", "assembly": "NOT RUN", "lint": "NOT RUN",
                      "runtime": "NOT RUN"}
            (root / "candidate-verification.json").write_bytes(
                (json.dumps(report, indent=2, sort_keys=True) + "\n").encode("utf-8"))
            if output.exists():
                raise ValueError("Private verification output appeared during validation")
            root.rename(output)
    print("Standard SWR package checks PASS: " + args.contract + "; no consumer build: " + actual)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--aar", required=True, type=Path)
    checksum = parser.add_mutually_exclusive_group(required=True)
    checksum.add_argument("--sha256")
    checksum.add_argument("--sha256-file", type=Path)
    parser.add_argument("--contract", choices=("release-candidate", "historical-standard"), default="release-candidate")
    parser.add_argument("--provenance", type=Path)
    parser.add_argument("--provenance-sha256")
    parser.add_argument("--readelf", type=Path)
    parser.add_argument("--readelf-sha256")
    parser.add_argument("--ndk", type=Path, help="Installed consumer NDK, independent of producer NDK")
    parser.add_argument("--output", type=Path)
    parser.add_argument("--verify-only", action="store_true")
    verify(parser.parse_args())
