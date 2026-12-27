#!/usr/bin/env python3
# Copyright 2025-2026 @NightMean (https://github.com/NightMean)
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
"""Update the list of Qualcomm NPU libraries that OlliteRT downloads on Snapdragon phones.

The app reads single files out of two published Maven packages. This script finds the position and
the checksum of each file, and writes them to QualcommNpuPackages.kt. It also copies the licence out
of the Qualcomm package, because the app shows it before the download. The licence link in the POM of
that package points to another agreement.

Run it when `litertNpuRuntime` in gradle/libs.versions.toml changes. LiteRT rejects a QNN runtime
that is older than the QAIRT SDK it was built with, so choose a QNN version that is not older.
"""
import argparse
import hashlib
import io
import re
import struct
import sys
import urllib.error
import urllib.request
import zipfile
from pathlib import Path

GRADLE_ROOT = Path(__file__).resolve().parent.parent
VERSIONS = GRADLE_ROOT / "gradle/libs.versions.toml"
KOTLIN = GRADLE_ROOT / "app/src/main/java/com/ollitert/llm/server/runtime/npu/QualcommNpuPackages.kt"
LICENSE = GRADLE_ROOT / "app/src/main/assets/qualcomm_npu_license.pdf"
LITERT_URL = ("https://dl.google.com/dl/android/maven2/com/google/ai/edge/litert/litert-npu-runtime-qualcomm/"
              "{0}/litert-npu-runtime-qualcomm-{0}.aar")
QNN_URL = "https://repo1.maven.org/maven2/com/qualcomm/qti/qnn-runtime/{0}/qnn-runtime-{0}.aar"
HEXAGON_VERSIONS = (73, 75, 79, 81)
LIBRARY_DIR = "jni/arm64-v8a/"
TIMEOUT_SECONDS = 60


class RemoteFile(io.RawIOBase):
    """Reads parts of a file on a web server, so that the large package is not downloaded completely."""

    def __init__(self, url):
        self.url, self.position = url, 0
        self.size = int(self._get(0, 0).headers["Content-Range"].rsplit("/", 1)[1])

    def _get(self, first, last):
        request = urllib.request.Request(self.url, headers={"Range": f"bytes={first}-{last}"})
        response = urllib.request.urlopen(request, timeout=TIMEOUT_SECONDS)
        if response.status != 206:
            raise OSError(f"{self.url}: expected HTTP 206 for a partial download, received {response.status}")
        return response

    def readable(self):
        return True

    def seekable(self):
        return True

    def tell(self):
        return self.position

    def seek(self, offset, whence=io.SEEK_SET):
        self.position = {io.SEEK_SET: 0, io.SEEK_CUR: self.position, io.SEEK_END: self.size}[whence] + offset
        return self.position

    def readinto(self, buffer):
        if self.position >= self.size or not buffer:
            return 0
        data = self._get(self.position, min(self.size, self.position + len(buffer)) - 1).read()
        buffer[:len(data)] = data
        self.position += len(data)
        return len(data)


def open_package(url):
    source = io.BufferedReader(RemoteFile(url), 1024 * 1024)
    return zipfile.ZipFile(source), source


def library_line(package, source, constant, name):
    info = package.getinfo(LIBRARY_DIR + name)
    if info.compress_type != zipfile.ZIP_DEFLATED:
        raise ValueError(f"{name}: expected a deflated entry, received compression type {info.compress_type}")
    checksum = hashlib.sha256(package.read(info)).hexdigest()
    # The local header can have other field lengths than the central directory.
    source.seek(info.header_offset)
    name_length, extra_length = struct.unpack("<HH", source.read(30)[26:30])
    offset = info.header_offset + 30 + name_length + extra_length
    return (f'NpuLibraryFile("{name}", {constant}, {offset}, {info.compress_size}, {info.file_size},\n'
            f'      "{checksum}"),')


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("qnn_version", help="version of com.qualcomm.qti:qnn-runtime, such as 2.52.0")
    arguments = parser.parse_args()
    match = re.search(r'^litertNpuRuntime = "([^"]+)"', VERSIONS.read_text(encoding="utf-8"), re.MULTILINE)
    if not match:
        raise ValueError(f"litertNpuRuntime is missing in {VERSIONS}")
    litert_version = match.group(1)

    litert, litert_source = open_package(LITERT_URL.format(litert_version))
    qnn, qnn_source = open_package(QNN_URL.format(arguments.qnn_version))
    shared = [library_line(litert, litert_source, "LITERT_URL", "libLiteRtDispatch_Qualcomm.so")]
    shared += [library_line(qnn, qnn_source, "QNN_URL", name) for name in ("libQnnHtp.so", "libQnnSystem.so")]
    versions = [(version, [library_line(qnn, qnn_source, "QNN_URL", f"libQnnHtpV{version}{part}.so")
                           for part in ("Stub", "Skel")]) for version in HEXAGON_VERSIONS]
    pdf = qnn.read("LICENSE.pdf")

    header = (Path(__file__).read_text(encoding="utf-8").split('"""')[0].split("\n", 1)[1]).strip()
    kotlin_header = "/*\n" + "\n".join(" *" + line[1:] for line in header.split("\n")) + "\n */"
    newline = "\n    "
    per_version = "\n".join(f"    {version} to listOf(\n      " + "\n      ".join(lines) + "\n    )," for version, lines in versions)
    LICENSE.write_bytes(pdf)
    KOTLIN.write_text(f'''{kotlin_header}
package com.ollitert.llm.server.runtime.npu

/** Written by `scripts/update_qualcomm_npu_libraries.py`. Do not edit it by hand. */
internal object QualcommNpuPackages {{
  const val LITERT_VERSION = "{litert_version}"
  const val QNN_VERSION = "{arguments.qnn_version}"

  /** Checksum of the licence file in the Qualcomm package. A new licence must be accepted again. */
  const val LICENSE_ID = "{hashlib.sha256(pdf).hexdigest()}"

  private const val LITERT_URL =
    "{LITERT_URL.format(litert_version)}"
  private const val QNN_URL =
    "{QNN_URL.format(arguments.qnn_version)}"

  val sharedFiles = listOf(
    {newline.join(shared)}
  )

  /** The other files, by Hexagon version. */
  val hexagonFiles = mapOf(
{per_version}
  )
}}
''', encoding="utf-8", newline="\n")
    print(f"Wrote {KOTLIN.name} and {LICENSE.name} for LiteRT {litert_version} and QNN {arguments.qnn_version}.")


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, KeyError, zipfile.BadZipFile) as error:
        detail = f" ({error.url})" if isinstance(error, urllib.error.HTTPError) else ""
        sys.exit(f"Could not update the Qualcomm NPU libraries: {error}{detail}")
