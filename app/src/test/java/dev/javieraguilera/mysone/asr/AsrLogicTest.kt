package dev.javieraguilera.mysone.asr

import dev.javieraguilera.mysone.data.ConvSource
import dev.javieraguilera.mysone.data.ConvState
import dev.javieraguilera.mysone.data.Conversation
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AsrLogicTest {

    // --- Resampler ---

    @Test fun `48 kHz a 16 kHz sobre una rampa toma una de cada tres`() {
        val ramp = FloatArray(4_800) { it.toFloat() }
        val out = Resampler(48_000).process(ramp)
        assertEquals(1_600, out.size)
        out.forEachIndexed { k, v -> assertEquals(3f * k, v, 1e-3f) }
    }

    @Test fun `8 kHz a 16 kHz interpola el punto medio`() {
        val ramp = FloatArray(800) { it.toFloat() }
        val out = Resampler(8_000).process(ramp)
        assertEquals(1_598, out.size) // tras la última muestra de entrada no hay vecina para interpolar
        out.forEachIndexed { k, v -> assertEquals(k / 2f, v, 1e-3f) }
    }

    @Test fun `trocear la entrada da lo mismo que pasarla entera`() {
        val noise = Random(7)
        val input = FloatArray(44_100) { noise.nextFloat() * 2 - 1 }
        val whole = Resampler(44_100).process(input)
        val streamed = Resampler(44_100)
        val rnd = Random(42)
        val parts = ArrayList<FloatArray>()
        var from = 0
        while (from < input.size) {
            val to = minOf(input.size, from + rnd.nextInt(0, 3_000)) // incluye bloques vacíos y de una muestra
            parts += streamed.process(input.copyOfRange(from, to))
            from = to
        }
        val joined = parts.fold(FloatArray(0)) { acc, p -> acc + p }
        assertArrayEquals(whole, joined, 1e-6f)
        assertEquals(16_000f, whole.size.toFloat(), 1f)
    }

    @Test fun `misma frecuencia no toca nada`() {
        val input = floatArrayOf(0.1f, -0.2f, 0.3f)
        assertArrayEquals(input, Resampler(16_000).process(input), 0f)
    }

    // --- Troceo del VAD ---

    @Test fun `un trozo de hasta 25 s queda igual`() {
        val samples = FloatArray(MAX_CHUNK_SAMPLES)
        val chunks = splitSpeech(123, samples)
        assertEquals(1, chunks.size)
        assertEquals(123L, chunks[0].startSample)
        assertTrue(chunks[0].samples === samples)
    }

    @Test fun `26 s se parte en dos mitades, no en 25 más 1`() {
        val chunks = splitSpeech(0, FloatArray(26 * SAMPLE_RATE))
        assertEquals(listOf(13 * SAMPLE_RATE, 13 * SAMPLE_RATE), chunks.map { it.samples.size })
    }

    @Test fun `los trozos son contiguos, no pasan de 25 s y conservan la posición absoluta`() {
        val start = 5_000_000_000L // más allá de int32
        val samples = FloatArray(61 * SAMPLE_RATE + 7) { it.toFloat() }
        val chunks = splitSpeech(start, samples)
        assertEquals(3, chunks.size)
        var expected = start
        for (c in chunks) {
            assertEquals(expected, c.startSample)
            assertTrue(c.samples.size <= MAX_CHUNK_SAMPLES)
            assertEquals((c.startSample - start).toFloat(), c.samples[0])
            expected += c.samples.size
        }
        assertEquals(start + samples.size, expected)
    }

    // --- PCM ---

    // --- Margen antes de cada trozo ---

    @Test fun `el margen añade lo anterior al trozo y retrasa su inicio`() {
        val history = AudioHistory(10)
        history.add(FloatArray(25) { it.toFloat() }) // guarda 15..24
        val chunk = withPreRoll(22, floatArrayOf(22f, 23f), history.snapshot(), notBefore = 0, preRoll = 4)
        assertEquals(18L, chunk.startSample)
        assertArrayEquals(floatArrayOf(18f, 19f, 20f, 21f, 22f, 23f), chunk.samples, 0f)
    }

    @Test fun `el margen no repite el trozo anterior ni se inventa lo que ya no está`() {
        val history = AudioHistory(10)
        history.add(FloatArray(25) { it.toFloat() })
        val snap = history.snapshot()
        assertEquals(20L, withPreRoll(22, floatArrayOf(22f), snap, notBefore = 20, preRoll = 4).startSample)
        assertEquals(15L, withPreRoll(17, floatArrayOf(17f), snap, notBefore = 0, preRoll = 4).startSample) // solo quedan 15 y 16
        val alone = withPreRoll(22, floatArrayOf(22f), null, notBefore = 0, preRoll = 4)
        assertEquals(22L, alone.startSample)
        assertEquals(1, alone.samples.size)
    }

    @Test fun `PCM16 ida y vuelta es exacto para muestras de AudioRecord`() {
        val shorts = shortArrayOf(0, 1, -1, 12_345, -12_345, Short.MAX_VALUE, Short.MIN_VALUE)
        val floats = FloatArray(shorts.size) { shorts[it] / 32768f } // como convierte la captura
        val bytes = PcmFiles.encode(floats)
        assertEquals(shorts.size * 2, bytes.size)
        assertEquals(0x39.toByte(), bytes[6]) // 12345 = 0x3039, little-endian
        assertArrayEquals(floats, PcmFiles.decode(bytes), 0f)
    }

    @Test fun `PCM16 recorta lo que se sale de -1 a 1`() {
        val back = PcmFiles.decode(PcmFiles.encode(floatArrayOf(1.5f, -2f)))
        assertEquals(32767 / 32768f, back[0], 0f)
        assertEquals(-1f, back[1], 0f)
    }

    @Test fun `PCM16 por fichero`() {
        val file = Files.createTempFile("pcm", ".pcm").toFile()
        try {
            val samples = FloatArray(1_000) { ((it % 200) - 100) / 128f }
            PcmFiles.write(file, samples)
            assertEquals(2_000L, file.length())
            assertArrayEquals(samples, PcmFiles.read(file), 0f)
        } finally {
            file.delete()
        }
    }

    @Test fun `WAV con chunk fmt de 18 bytes y chunk extra`() {
        val pcm = PcmFiles.encode(floatArrayOf(0.5f, -0.25f, 0f))
        val wav = ByteBuffer.allocate(12 + 8 + 18 + 8 + 3 + 1 + 8 + pcm.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(0); put("WAVE".toByteArray())
            put("fmt ".toByteArray()); putInt(18)
            putShort(1); putShort(1); putInt(16_000); putInt(32_000); putShort(2); putShort(16); putShort(0)
            put("LIST".toByteArray()); putInt(3); put(byteArrayOf(1, 2, 3, 0)) // tamaño impar: lleva relleno
            put("data".toByteArray()); putInt(pcm.size); put(pcm)
        }.array()
        assertArrayEquals(floatArrayOf(0.5f, -0.25f, 0f), PcmFiles.readWav(wav), 0f)
    }

    @Test fun `el WAV de la autoprueba se lee entero`() {
        val bytes = File("src/main/assets/selftest_es.wav").readBytes()
        val samples = PcmFiles.readWav(bytes)
        assertTrue(samples.size > SAMPLE_RATE) // más de 1 s
        assertTrue(samples.size >= (bytes.size - 100) / 2)
        assertTrue(samples.any { it != 0f })
    }

    // --- Verificación SHA-256 ---

    @Test fun `copia verificada con hash correcto deja el fichero y nada más`() = withDir { dir ->
        val data = Random(1).nextBytes(200_000)
        val src = File(dir, "src").apply { writeBytes(data) }
        val dst = File(dir, "out/encoder.onnx").apply { parentFile!!.mkdirs() }
        assertTrue(copyVerified(src, dst, data.size.toLong(), sha256(data).uppercase()))
        assertArrayEquals(data, dst.readBytes())
        assertFalse(File(dst.path + ".part").exists())
    }

    @Test fun `copia verificada con hash o tamaño erróneos no deja nada`() = withDir { dir ->
        val data = Random(2).nextBytes(10_000)
        val src = File(dir, "src").apply { writeBytes(data) }
        val dst = File(dir, "tokens.txt")
        val wrong = sha256(data).replaceRange(0, 1, if (sha256(data)[0] == '0') "1" else "0")
        assertFalse(copyVerified(src, dst, data.size.toLong(), wrong))
        assertFalse(copyVerified(src, dst, data.size + 1L, sha256(data)))
        assertFalse(dst.exists())
        assertFalse(File(dst.path + ".part").exists())
    }

    @Test fun `sin hash publicado basta con el tamaño`() = withDir { dir ->
        val data = "<blk> 0\n".toByteArray()
        val src = File(dir, "src").apply { writeBytes(data) }
        assertFalse(copyVerified(src, File(dir, "a"), data.size - 1L, null))
        assertTrue(copyVerified(src, File(dir, "b"), data.size.toLong(), null))
        assertArrayEquals(data, File(dir, "b").readBytes())
    }

    @Test fun `limpia espacios del texto reconocido`() {
        assertEquals("Hola, ¿qué tal?", cleanText("  Hola,\n  ¿qué   tal? "))
        assertEquals("A las 9.", cleanText("A las 9."))
    }

    @Test fun `solo puntuación cuenta como nada dicho`() {
        assertEquals("", cleanText(" . "))
        assertEquals("", cleanText("¿?"))
        assertEquals("", cleanText(""))
    }

    @Test fun `quita los tokens de control que deja escapar Canary`() {
        assertEquals("Antonio estaba ya de pie.", cleanText("<|nodiarize|><|nodiarize|> Antonio estaba ya de pie."))
        assertEquals("", cleanText("<|nodiarize|>".repeat(100)))
    }

    @Test fun `recorta los bucles de Canary`() {
        assertEquals("", cleanText("sí ".repeat(460)))
        assertEquals("", cleanText("Sí, " + "sí, ".repeat(88)))
        assertEquals("Oh, no.", cleanText("Oh" + ", no".repeat(62) + "."))
        assertEquals("Una factura de tarjeta de crédito.", cleanText("Una factura de tarjeta" + " de crédito".repeat(12) + "."))
        assertEquals("Hola. Que la verdad es adiós", cleanText("Hola. " + "Que la verdad es ".repeat(26) + "adiós"))
    }

    @Test fun `no toca las repeticiones que se dicen de verdad`() {
        listOf(
            "Ah, vale, perdón, sí, sí, sí, sí, que reconozco ese pago.",
            "El código es siete siete siete siete siete siete.",
            "¿Qué pasa con la comida? ¿Qué pasa con la comida? ¿Qué pasa con la comida?",
            "no no no no no no no no no",
            "0 0 0 0 0 0 0 0 0 0 0 0",
        ).forEach { assertEquals(it, cleanText(it)) }
    }

    @Test fun `recupera la ñ que Canary cambia por un corte de palabra`() {
        assertEquals("Hola, esto es una prueba de transcripción en español.", cleanText("Hola, esto es una prueba de transcripción en espa ol.", fixEnye = true))
        assertEquals("El niño de España tiene cinco años.", cleanText("El ni o de Espa a tiene cinco a os.", fixEnye = true))
        assertEquals("Recuérdame mañana a las diez de la mañana", cleanText("Recuérdame  ma ana a las diez de la ma\nana", fixEnye = true))
        assertEquals("El señor Muñoz, cumpleaños. ESPAÑA", cleanText("El se or Mu oz, cumplea os. ESPA A", fixEnye = true))
        assertEquals("Mañana llamo.", cleanText("Ma ana llamo.", fixEnye = true))
    }

    @Test fun `no pega dos palabras que existen por separado`() {
        assertEquals("ni a mí me gusta, se a ido y le a dado", cleanText("ni a mí me gusta, se a ido y le a dado", fixEnye = true))
        assertEquals("la casa es grande", cleanText("la casa es grande", fixEnye = true))
    }

    @Test fun `sin fixEnye (Parakeet) no toca las palabras`() {
        assertEquals("Este a o voy a la monta a.", cleanText("Este a o  voy a la monta a."))
    }

    // --- Recomendación de modelo por RAM ---

    @Test fun `Parakeet desde 6 GB y Canary por debajo o sin dato`() {
        assertEquals("parakeet-v3", recommendedModelId(8, "es"))
        assertEquals("parakeet-v3", recommendedModelId(6, "es"))
        assertEquals("canary-180m-es", recommendedModelId(5, "es"))
        assertEquals("canary-180m-es", recommendedModelId(0, "en"))
    }

    @Test fun `con un idioma que Canary no entiende se propone Parakeet`() {
        assertEquals("parakeet-v3", recommendedModelId(4, "it"))
        assertEquals("es", canaryLanguage(phone = java.util.Locale.ITALIAN))
        assertEquals("de", canaryLanguage(phone = java.util.Locale.GERMANY))
    }

    @Test fun `el idioma elegido en Ajustes manda sobre el del telefono`() {
        assertEquals("es", canaryLanguage("es", phone = java.util.Locale.US))
        assertEquals("en", canaryLanguage("", phone = java.util.Locale.US))
        assertEquals("en", canaryLanguage("xx", phone = java.util.Locale.US)) // valor viejo o roto: el del teléfono
        assertTrue(fixEnye("canary-180m-es", "es"))
        assertFalse(fixEnye("canary-180m-es", "en"))
        assertFalse(fixEnye("parakeet-v3", "es"))
    }

    // --- Modelo elegido sin instalar ---

    @Test fun `si el elegido falta y hay otro instalado se elige ese`() {
        val canary = "canary-180m-es"
        val parakeet = "parakeet-v3"
        // Borrado el elegido (o "Ahora no" con otro marcado): pasa al instalado.
        assertEquals(parakeet, fallbackModelId(mapOf(canary to ModelInstall.NotInstalled, parakeet to ModelInstall.Installed), canary))
        assertEquals(parakeet, fallbackModelId(mapOf(canary to ModelInstall.Failed("x"), parakeet to ModelInstall.Installed), canary))
        // El elegido vale, o se está bajando a propósito, o no hay otro: se deja.
        assertEquals(null, fallbackModelId(mapOf(canary to ModelInstall.Installed, parakeet to ModelInstall.Installed), canary))
        assertEquals(null, fallbackModelId(mapOf(canary to ModelInstall.Downloading(0.3f), parakeet to ModelInstall.Installed), canary))
        assertEquals(null, fallbackModelId(mapOf(canary to ModelInstall.Verifying, parakeet to ModelInstall.Installed), canary))
        assertEquals(null, fallbackModelId(mapOf(canary to ModelInstall.NotInstalled, parakeet to ModelInstall.Downloading(0.5f)), canary))
    }

    @Test fun `la descarga que espera red se mira cada 30 s si nadie la ve`() {
        assertEquals(1_000L, pollDelayMs(waiting = null, observed = false))
        assertEquals(1_000L, pollDelayMs(waiting = DownloadWait.WIFI, observed = true))
        assertEquals(30_000L, pollDelayMs(waiting = DownloadWait.WIFI, observed = false))
        assertEquals(30_000L, pollDelayMs(waiting = DownloadWait.NETWORK, observed = false))
    }

    // --- Audio ya importado ---

    @Test fun `con la misma fecha de modificación solo es el mismo audio si dura lo mismo`() {
        val end = 1_792_058_400_000L
        fun imported(id: Long, ms: Long) = Conversation(id = id, startedAt = end - ms, endedAt = end, source = ConvSource.IMPORT, state = ConvState.DONE)
        val conv2 = imported(1, 15_875)
        val conv1 = imported(2, 24_425)
        assertEquals(null, sameAudio(listOf(conv2), 24_425)) // conv1 con la fecha de conv2: otro audio
        assertEquals(conv1, sameAudio(listOf(conv2, conv1), 24_425))
        assertEquals(conv1, sameAudio(listOf(conv1), 24_900)) // la cabecera redondea
        assertEquals(null, sameAudio(emptyList(), 24_425)) // la suya se borró
    }

    private fun sha256(data: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    private fun withDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("asr").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }
}
