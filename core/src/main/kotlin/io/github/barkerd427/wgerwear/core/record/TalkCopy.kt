package io.github.barkerd427.wgerwear.core.record

/**
 * The talk-test copy shared with the assistant's `watch_copy.json`; never edited here. On the watch it
 * is compiled in from `res/values/talk.xml`, which a parity test checks against the fixture.
 *
 * [talkMaxStages] is the talk-test protocol's stage count (`talk_max_stages`, exported by watch_copy):
 * the recording's cap.
 */
data class TalkCopy(
    val talkSafety: String,
    val talkStageMinutes: Int,
    val talkMaxStages: Int,
)
