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

package com.ollitert.llm.server.ui.modelmanager.speech

/** In the language of the voice, so not in the resources, which have the language of the app. */
private val SAMPLES = mapOf(
  "en" to "Hello! This is how I sound.",
  "es" to "¡Hola! Así suena mi voz.",
  "fr" to "Bonjour ! Voici ma voix.",
  "it" to "Ciao! Questa è la mia voce.",
  "de" to "Hallo! So klinge ich.",
  "pt" to "Olá! Esta é a minha voz.",
  "nl" to "Hallo! Zo klink ik.",
  "hi" to "नमस्ते! यह मेरी आवाज़ है।",
  "ja" to "こんにちは。これが私の声です。",
  "zh" to "你好！这是我的声音。",
)

/** @param language a tag such as "pt-BR", or an empty text */
internal fun voiceSample(language: String): String = SAMPLES[language.substringBefore('-').lowercase()] ?: SAMPLES.getValue("en")
