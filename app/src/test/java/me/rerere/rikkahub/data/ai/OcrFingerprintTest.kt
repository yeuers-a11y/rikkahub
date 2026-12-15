package me.rerere.rikkahub.data.ai

import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OcrFingerprintTest {
    private val ocrModel = Model(modelId = "ocr", inputModalities = listOf(Modality.TEXT, Modality.IMAGE))
    private val provider = ProviderSetting.OpenAI(apiKey = "wrong", models = listOf(ocrModel))
    private val chatModel = Model(modelId = "chat", inputModalities = listOf(Modality.TEXT))

    private fun settings(provider: ProviderSetting) =
        Settings(providers = listOf(provider), ocrModelId = ocrModel.id)

    @Test
    fun `fixing the ocr provider changes the fingerprint`() {
        assertNotEquals(
            ocrFingerprint(chatModel, settings(provider)),
            ocrFingerprint(chatModel, settings(provider.copy(apiKey = "right"))),
        )
    }

    @Test
    fun `refreshing the model list keeps the fingerprint`() {
        assertEquals(
            ocrFingerprint(chatModel, settings(provider)),
            ocrFingerprint(chatModel, settings(provider.copy(models = listOf(ocrModel, Model(modelId = "new"))))),
        )
    }

    @Test
    fun `image capable chat model does not depend on ocr settings`() {
        assertNull(ocrFingerprint(ocrModel, settings(provider)))
    }
}
