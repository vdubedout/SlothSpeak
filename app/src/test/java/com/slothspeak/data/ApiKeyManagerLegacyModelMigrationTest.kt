package com.slothspeak.data

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Persisted-model migration for issue #19: an upgrading user may still have a
 * Deep Research id stored in SharedPreferences. Those must resolve to a valid
 * current model of the same family instead of a retired/invalid id.
 *
 * Uses the plain-prefs constructor (no Android Keystore), like ApiKeyManagerTtsDeleteTest.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class ApiKeyManagerLegacyModelMigrationTest {

    private lateinit var prefs: SharedPreferences
    private lateinit var manager: ApiKeyManager

    @Before
    fun setUp() {
        val context: Context = ApplicationProvider.getApplicationContext()
        prefs = context.getSharedPreferences("test_api_keys_legacy_models", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        manager = ApiKeyManager(prefs)
    }

    @After
    fun tearDown() {
        prefs.edit().clear().commit()
    }

    @Test
    fun selectedModel_migratesLegacyOpenAiDeepResearchToOpenAiDefault() {
        prefs.edit().putString("selected_model", "o3-deep-research").commit()

        assertEquals(ApiKeyManager.MODEL_ASTRA, manager.getSelectedModel())
    }

    @Test
    fun selectedModel_migratesLegacyGeminiDeepResearchToGeminiDefault() {
        prefs.edit().putString("selected_model", "deep-research-max-preview-04-2026").commit()

        assertEquals(ApiKeyManager.MODEL_GEMINI_CARBON, manager.getSelectedModel())
    }

    @Test
    fun builtinModel_migratesLegacyDeepResearchIdsPerProvider() {
        prefs.edit()
            .putString("llm_model_${ApiKeyManager.LLM_PROVIDER_OPENAI}", "o3-deep-research")
            .putString(
                "llm_model_${ApiKeyManager.LLM_PROVIDER_GEMINI}",
                "deep-research-max-preview-04-2026"
            )
            .commit()

        assertEquals(
            ApiKeyManager.MODEL_ASTRA,
            manager.getBuiltinModel(ApiKeyManager.LLM_PROVIDER_OPENAI)
        )
        assertEquals(
            ApiKeyManager.MODEL_GEMINI_CARBON,
            manager.getBuiltinModel(ApiKeyManager.LLM_PROVIDER_GEMINI)
        )
    }

    @Test
    fun migratedLegacyIds_areSelectableByTheirFamily() {
        prefs.edit().putString("selected_model", "o3-deep-research").commit()
        assertEquals(ApiKeyManager.MODEL_ASTRA, manager.getSelectedModel())
        assertEquals(true, ApiKeyManager.supportsOpenAiReasoningEffort(manager.getSelectedModel()))

        prefs.edit().putString("selected_model", "deep-research-max-preview-04-2026").commit()
        assertEquals(ApiKeyManager.MODEL_GEMINI_CARBON, manager.getSelectedModel())
        assertEquals(true, ApiKeyManager.supportsGeminiThinking(manager.getSelectedModel()))
    }

    @Test
    fun currentModel_isReturnedUnchanged() {
        prefs.edit().putString("selected_model", ApiKeyManager.MODEL_SOL).commit()

        assertEquals(ApiKeyManager.MODEL_SOL, manager.getSelectedModel())
    }
}
