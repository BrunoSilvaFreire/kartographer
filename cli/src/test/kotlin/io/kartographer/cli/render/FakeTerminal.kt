package io.kartographer.cli.render

import com.jakewharton.mosaic.terminal.AnsiLevel
import com.jakewharton.mosaic.terminal.Event
import com.jakewharton.mosaic.terminal.Terminal
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * A [Terminal] that is not attached to anything.
 *
 * Mosaic composes against whatever terminal it is handed, so a fake one lets the TUI's
 * composables, key handling and prompt pane run headlessly in a unit test. Keys are injected
 * through [send] exactly as the real terminal's event loop would deliver them.
 */
class FakeTerminal(
    columns: Int = 100,
    rows: Int = 40,
) : Terminal {

    private val eventChannel = Channel<Event>(Channel.UNLIMITED)

    override val name: String = "fake"
    override val interactive: Boolean = true

    override val state: Terminal.State = object : Terminal.State {
        override val focused: StateFlow<Boolean> = MutableStateFlow(true)
        override val theme: StateFlow<Terminal.Theme> = MutableStateFlow(Terminal.Theme.Dark)
        override val size: StateFlow<Terminal.Size> =
            MutableStateFlow(Terminal.Size(columns, rows, columns, rows))
    }

    override val capabilities: Terminal.Capabilities = object : Terminal.Capabilities {
        override val ansiLevel: AnsiLevel = AnsiLevel.TRUECOLOR
        override val cursorVisibility: Boolean = false
        override val focusEvents: Boolean = false
        override val inBandResizeEvents: Boolean = false
        override val kittyGraphics: Boolean = false
        override val kittyKeyboard: Boolean = false
        override val kittyNotifications: Boolean = false
        override val kittyPointerShape: Boolean = false
        override val kittyTextSizingScale: Boolean = false
        override val kittyTextSizingWidth: Boolean = false
        override val kittyUnderline: Boolean = false
        override val synchronizedOutput: Boolean = false
        override val themeEvents: Boolean = false
    }

    override val events: ReceiveChannel<Event> = eventChannel

    fun send(event: Event) {
        eventChannel.trySend(event)
    }

    /** Ends the terminal's event stream, which is how a real session ends. */
    fun endEvents() {
        eventChannel.close()
    }

    override fun close() {
        eventChannel.close()
    }
}
