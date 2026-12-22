package io.github.barkerd427.wgerwear.record

import android.content.res.Resources
import io.github.barkerd427.wgerwear.R
import io.github.barkerd427.wgerwear.core.record.TalkCopy

/** The compiled-in talk-test copy (`res/values/talk.xml`, checked by TalkCopyParityTest). */
fun talkCopy(res: Resources) = TalkCopy(
    talkSafety = res.getString(R.string.talk_safety),
    talkStageMinutes = res.getInteger(R.integer.talk_stage_minutes),
    talkMaxStages = res.getInteger(R.integer.talk_max_stages),
)
