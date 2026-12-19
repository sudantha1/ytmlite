package com.sonicpulse.music.player

import android.content.Context
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink

/**
 * Puts [SoundFxAudioProcessor] into the player's audio path.
 *
 * `DefaultRenderersFactory.buildAudioSink` is the only Media3 hook that lets an app own the sink
 * without re-implementing renderer construction, so everything else (offload support, float output,
 * AudioTrack playback params, the Sonic speed/pitch processor the sink always installs) stays at the
 * library defaults.
 */
@OptIn(UnstableApi::class)
class SoundRenderersFactory(context: Context) : DefaultRenderersFactory(context) {

    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean
    ): AudioSink? = DefaultAudioSink.Builder()
        .setEnableFloatOutput(enableFloatOutput)
        .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
        .setAudioProcessors(arrayOf<AudioProcessor>(SoundFxAudioProcessor()))
        .build()
}
