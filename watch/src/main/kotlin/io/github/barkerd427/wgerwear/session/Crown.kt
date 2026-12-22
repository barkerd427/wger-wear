package io.github.barkerd427.wgerwear.session

/**
 * Rotary pixels per crown step. Engineering choice: one step per detent on a detented crown, about
 * one step per 1/10 turn on a smooth one.
 */
const val CROWN_DETENT_PX = 48f

/** Crown pixels to whole steps, keeping the remainder for the next event. */
class CrownSteps(private val perStep: Float = CROWN_DETENT_PX) {
    private var acc = 0f

    fun add(px: Float): Int {
        acc += px
        val steps = (acc / perStep).toInt()
        acc -= steps * perStep
        return steps
    }
}
