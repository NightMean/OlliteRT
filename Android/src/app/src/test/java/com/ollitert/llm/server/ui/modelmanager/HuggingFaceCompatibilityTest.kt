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
package com.ollitert.llm.server.ui.modelmanager

import com.ollitert.llm.server.common.withoutMediaTekPackage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HuggingFaceCompatibilityTest {
  @Test fun memoryThresholdOnlyAppliesToKnownPositiveValues() {
    assertTrue(mayWorkOnDevice("model.litertlm", 50, 100, ""))
    assertFalse(mayWorkOnDevice("model.litertlm", 51, 100, ""))
    assertTrue(mayWorkOnDevice("model.litertlm", null, 100, ""))
    assertTrue(mayWorkOnDevice("model.litertlm", 51, null, ""))
    assertTrue(mayWorkOnDevice("model.litertlm", 51, 0, ""))
  }

  @Test fun qualcommChipNamesMatchPhonesWithTheSameHexagonVersion() {
    assertTrue(mayWorkOnDevice("MODEL_SM8550.litertlm", 1, 100, "QTI sm8550 kalama qcom"))
    assertTrue(mayWorkOnDevice("model_Qualcomm_QCS8275.litertlm", 1, 100, "QTI sm8650 pineapple qcom"))
    assertFalse(mayWorkOnDevice("model_Qualcomm_QCS8275.litertlm", 1, 100, "QTI sm8750 sun qcom"))
    assertFalse(mayWorkOnDevice("model_Qualcomm_QCS8275.litertlm", 1, 100, "Google tensor g5"))
    assertFalse(mayWorkOnDevice("model_sm8650_uncompiled.litertlm", 1, 100, "QTI sm8650 pineapple qcom"))
    assertFalse(mayWorkOnDevice("model_sm8450.litertlm", 1, 100, "QTI sm8450 taro qcom"))
  }

  @Test fun mediaTekChipNamesMustMatchThePhone() {
    assertTrue(mayWorkOnDevice("model_MediaTek_MT6991.litertlm", 1, 100, "Mediatek mt6991 mt6991 mt6991"))
    assertFalse(mayWorkOnDevice("model_MediaTek_MT6991.litertlm", 1, 100, "Mediatek mt6993 mt6993 mt6993"))
    assertFalse(mayWorkOnDevice("model_mt6886.litertlm", 1, 100, "Mediatek mt6886 mt6886 mt6886"))
    assertEquals("mt6983", withoutMediaTekPackage("mt6983z/tcza"))
    assertEquals("sm8650", withoutMediaTekPackage("sm8650"))
  }

  /** A local import has only this check, so the filename must rule out every other chip. */
  @Test fun npuCodeWithoutAChipNameUsesTheChipInTheFilename() {
    assertTrue(unnamedNpuCodeMayRunOn("model_sm8650.litertlm", "QTI sm8650 pineapple qcom"))
    assertFalse(unnamedNpuCodeMayRunOn("model_sm8750.litertlm", "QTI sm8650 pineapple qcom"))
    assertFalse(unnamedNpuCodeMayRunOn("model_mt6991.litertlm", "QTI sm8650 pineapple qcom"))
    assertFalse(unnamedNpuCodeMayRunOn("model_sm8650.litertlm", "Google tensor g5"))
  }

  @Test fun tensorChipNamesMustMatchThePhone() {
    assertFalse(mayWorkOnDevice("model_Google_Tensor_G5.litertlm", 1, 100, "Google tensor"))
    assertFalse(mayWorkOnDevice("model_Google_Tensor_G5.litertlm", 1, 100, "unknown"))
    assertTrue(mayWorkOnDevice("model_Google_Tensor_G5.litertlm", 1, 100, "Google tensor g5"))
    assertFalse(mayWorkOnDevice("model_Google_Tensor_G5.litertlm", 1, 100, "Google tensor g6"))
  }

  @Test fun recognizesVendorCluesWithoutReadingDirectories() {
    assertFalse(mayWorkOnDevice("model_nvidia.litertlm", 1, 100, "MediaTek"))
    assertFalse(mayWorkOnDevice("model_snapdragon.litertlm", 1, 100, "MediaTek"))
    assertTrue(mayWorkOnDevice("nvidia/model.litertlm", 1, 100, "MediaTek"))
  }
}
