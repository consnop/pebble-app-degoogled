package com.anopticlabs.gravel.transcription

/** One audio file as the server upload's `file` part. */
class AudioUpload(val bytes: ByteArray, val fileName: String, val contentType: String)

/**
 * Shrinks a dictation's audio before it goes to the user's server. Raw 16 kHz PCM is 32 KB per
 * second of speech, which a slow uplink (public Wi-Fi) cannot carry inside the watch's deadline.
 */
fun interface DictationAudioCompressor {
    /** [pcm16] (mono, 16-bit little-endian, at [sampleRate]) as a compressed file; throws when it cannot. */
    suspend fun compress(pcm16: ByteArray, sampleRate: Int): AudioUpload
}
