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
  const val LITERT_VERSION = "2.4.1"
  const val QNN_VERSION = "2.52.0"

  /** Checksum of the licence file in the Qualcomm package. A new licence must be accepted again. */
  const val LICENSE_ID = "ec1dccfdcba5c6e64126e84199b8362bf4999107bfa567ebe831dbb4c461692b"

  private const val LITERT_URL =
    "https://dl.google.com/dl/android/maven2/com/google/ai/edge/litert/litert-npu-runtime-qualcomm/2.4.1/litert-npu-runtime-qualcomm-2.4.1.aar"
  private const val QNN_URL =
    "https://repo1.maven.org/maven2/com/qualcomm/qti/qnn-runtime/2.52.0/qnn-runtime-2.52.0.aar"

  val sharedFiles = listOf(
    NpuLibraryFile("libLiteRtDispatch_Qualcomm.so", LITERT_URL, 399373, 185344, 461880,
      "a5cdbc8da207eae2f9822fe6b19c61a8d26a584dbc71bb7a986b82195887a74e"),
    NpuLibraryFile("libQnnHtp.so", QNN_URL, 6536160, 1938204, 4902376,
      "10cefeda0429dd2ebe022d1b7e026ca6b04c2e7245c14d292b1ac93bc2a49a4b"),
    NpuLibraryFile("libQnnSystem.so", QNN_URL, 80543437, 1548710, 4225816,
      "dfad964db348edb8c2f1b5c663029e8a4b3220fe547742de7429a9c172f8c3fd"),
  )

  /** The other files, by Hexagon version. */
  val hexagonFiles = mapOf(
    73 to listOf(
      NpuLibraryFile("libQnnHtpV73Stub.so", QNN_URL, 59258194, 297911, 814008,
      "0a670eb1aa05a60b2a0449c5af873723b7879337712f9d253691f8ecfa021134"),
      NpuLibraryFile("libQnnHtpV73Skel.so", QNN_URL, 54552761, 4705370, 20284360,
      "3c35288c0179311ae943ef9b65c1f166d973937450077925dc789afb43e8a41f"),
    ),
    75 to listOf(
      NpuLibraryFile("libQnnHtpV75Stub.so", QNN_URL, 64277596, 297908, 814008,
      "ed5584de3c74901a74aca989aeab4081a67e22f9fb6cfcc34a56e8efb4441a5e"),
      NpuLibraryFile("libQnnHtpV75Skel.so", QNN_URL, 59556168, 4721365, 20263852,
      "f6f6d9c0130ad13a47ea6693143baa62569bbaa35e0f7b5c5365782046d76d70"),
    ),
    79 to listOf(
      NpuLibraryFile("libQnnHtpV79Stub.so", QNN_URL, 69339149, 297918, 814008,
      "f0190e56f2069ad27f88b7b4d22482942da1258da9f7a54a568cdb4d4e387ae3"),
      NpuLibraryFile("libQnnHtpV79Skel.so", QNN_URL, 64575567, 4763519, 20085304,
      "3c65767ae10b2638be5e6893f284fd410ae76b0fa53ec617817c2ee3b91261ab"),
    ),
    81 to listOf(
      NpuLibraryFile("libQnnHtpV81Stub.so", QNN_URL, 74791689, 307764, 838632,
      "510c62597b69f10118dff4311cc9f7e36d5069a616ef7bee6d60866544043f3b"),
      NpuLibraryFile("libQnnHtpV81Skel.so", QNN_URL, 69637130, 5154496, 21284460,
      "6779807367876702654a0101933f8a39c05610c37e7ddead2c4928d27de989d6"),
    ),
  )
}
