package com.dash.agent

/** Sico-GUI's twelve actions. Coordinates are normalised to 0..1000 of the screenshot. */
sealed interface Action {
    data class Click(val x: Int, val y: Int) : Action
    data class DoubleTap(val x: Int, val y: Int) : Action
    data class LongPress(val x: Int, val y: Int) : Action
    data class Drag(val x1: Int, val y1: Int, val x2: Int, val y2: Int) : Action
    data class InputText(val text: String) : Action
    data class Scroll(val direction: Direction) : Action
    data object Back : Action
    data object Home : Action
    /** Opens an installed app by name. Only online models use this. */
    data class OpenApp(val name: String) : Action
    data object Enter : Action
    data object Wait : Action
    /** Ends the task with a reply to the user. Not executed on the device. */
    data class Answer(val text: String) : Action
    /** Ends the task as complete or infeasible. Not executed on the device. */
    data class Status(val complete: Boolean) : Action

    enum class Direction { UP, DOWN, LEFT, RIGHT }

    val terminal get() = this is Answer || this is Status
}

/** One step of local-model output: the action plus Sico's own one-line progress note. */
data class Prediction(
    val action: Action,
    val summary: String,
    val raw: String,
    val ms: Long,
    /** Which engine produced it, as reported by llama.cpp ("gpu"/"cpu"); null when unknown. */
    val device: String? = null,
)

/** The local executor. Sico is the only component that chooses actions. */
interface Executor {
    suspend fun predict(task: String, history: List<String>, screenshot: java.io.File): Prediction
}
