/*
 * Copyright 2025-2026 @NightMean (https://github.com/NightMean)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.ollitert.llm.server.runtime.npu

/** Written by `scripts/update_qualcomm_npu_libraries.py`. Do not edit it by hand. */
internal object QualcommNpuPackages {
  const val LITERT_VERSION = "2.5.0"
  const val QNN_VERSION = "2.53.0"

  /** Checksum of the licence file in the Qualcomm package. A new licence must be accepted again. */
  const val LICENSE_ID = "ec1dccfdcba5c6e64126e84199b8362bf4999107bfa567ebe831dbb4c461692b"

  private const val LITERT_URL =
    "https://dl.google.com/dl/android/maven2/com/google/ai/edge/litert/litert-npu-runtime-qualcomm/2.5.0/litert-npu-runtime-qualcomm-2.5.0.aar"
  private const val QNN_URL =
    "https://repo1.maven.org/maven2/com/qualcomm/qti/qnn-runtime/2.53.0/qnn-runtime-2.53.0.aar"

  val sharedFiles = listOf(
    NpuLibraryFile("libLiteRtDispatch_Qualcomm.so", LITERT_URL, 410878, 202676, 494744,
      "fd9bf0a5f08ead80557e8a51f29381abdec750e3db49f18985354a0b5cde126e"),
    NpuLibraryFile("libQnnHtp.so", QNN_URL, 7151637, 2042857, 5124472,
      "327c4d8d0fde344f179e01a45d5f1a87ceb8b2781dc832ee40a16b00ad6354a3"),
    NpuLibraryFile("libQnnSystem.so", QNN_URL, 82671573, 1568465, 4319464,
      "edb7a38e50fb1351aa45a21150bf7b21f04ee9ff1276d4e420c23d5462141de3"),
  )

  /** The other files, by Hexagon version. */
  val hexagonFiles = mapOf(
    73 to listOf(
      NpuLibraryFile("libQnnHtpV73Stub.so", QNN_URL, 60725058, 298856, 816224,
      "7398b503abec7f3d8b835cdb06787c8e253b7e6527ed1926d7a5bcd969ac27cb"),
      NpuLibraryFile("libQnnHtpV73Skel.so", QNN_URL, 55862457, 4862538, 20852764,
      "ca2a2b232060b49d521db80ec76ab32bb8e3485975ae4e1858f6fc4bc3985e9c"),
    ),
    75 to listOf(
      NpuLibraryFile("libQnnHtpV75Stub.so", QNN_URL, 65899902, 298857, 816224,
      "843537f1c80c42beecc02df1102a80cd5e6be33cf72383d85035fd9127fbf771"),
      NpuLibraryFile("libQnnHtpV75Skel.so", QNN_URL, 61023977, 4875862, 20832256,
      "5400214425fae9881fb1e482f9c237c2a354c228d72faf43331fd670b5decf6e"),
    ),
    79 to listOf(
      NpuLibraryFile("libQnnHtpV79Stub.so", QNN_URL, 71131032, 298852, 816224,
      "857c2ee1ffc341c92284a4247f0259b1a6179fd6cc62d680266368c49589ed7e"),
      NpuLibraryFile("libQnnHtpV79Skel.so", QNN_URL, 66198822, 4932147, 20689620,
      "d367934aa9342ac617e2b7d835be60fd24c5742d8a33dca4e5405260577600d4"),
    ),
    81 to listOf(
      NpuLibraryFile("libQnnHtpV81Stub.so", QNN_URL, 76746233, 308517, 840848,
      "867dc9c397f974fa7d1d52d055d47bc9aaf6cf81ba0d6ba685d230c94323bb9e"),
      NpuLibraryFile("libQnnHtpV81Skel.so", QNN_URL, 71429947, 5316223, 21864068,
      "a1e4523c02da0b8eb8e7052d10e1fd9821d4ab9a91e841ff3ed35624e5c2f449"),
    ),
  )
}
