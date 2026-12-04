package cz.craftplan.app

/** No access to preferences, files, Android lifecycle objects or document state. */
internal class ProductEditorDiagnosticSession(
    private val buffer: ProductEditorDiagnosticBuffer = ProductEditorDiagnosticBuffer(),
) {
    var enabled = false
        private set
    private var foreground = false
    private var editorVisible = false
    private var fault = false

    val recording get() = buffer.isRecording
    val faulted get() = fault

    fun setEnabled(value: Boolean) {
        enabled = value
        if (!value) fault = false
        reconcile()
    }

    fun setForeground(value: Boolean) {
        foreground = value
        reconcile()
    }

    fun setEditorVisible(value: Boolean) {
        editorVisible = value
        reconcile()
    }

    fun capture(): ProductDiagnosticCapture? = buffer.capture()

    fun record(
        event: ProductEditorDiagnosticBuffer.Event,
        atNanos: Long? = null,
        frameTiming: ProductEditorDiagnosticBuffer.FrameTiming? = null,
    ) {
        if (!recording) return
        buffer.record(event, atNanos, frameTiming)
        if (buffer.faulted) fault = true
    }

    private fun reconcile() {
        if (!enabled || !foreground || !editorVisible || fault) {
            buffer.stop()
        } else if (!recording) {
            buffer.start()
            if (buffer.faulted) fault = true
            record(ProductEditorDiagnosticBuffer.Event.EDITOR_OPENED)
        }
    }
}
