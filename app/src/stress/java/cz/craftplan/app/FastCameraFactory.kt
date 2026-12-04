package cz.craftplan.app

import android.content.Context
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import java.io.File

internal fun createFastCameraPort(
    context: Context, cameraId: String, nativeJpeg: FastCameraSize,
    onReady: (Boolean) -> Unit, onClosed: () -> Unit,
): FastCameraPort = object : FastCameraPort {
    private var trial: Camera2PrivateTrial? = null
    private var geometry: Camera2PreviewGeometry? = null
    private var closing = false
    private var notified = false

    private fun notifyClosed() {
        if (notified) return
        notified = true
        closing = true
        trial = null
        onReady(false)
        onClosed()
    }

    override val view = TextureView(context).also { textureView ->
        textureView.setOpaque(false)
        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                if (closing || trial != null) return
                val rotation = when (textureView.display?.rotation) {
                    Surface.ROTATION_90 -> 90
                    Surface.ROTATION_180 -> 180
                    Surface.ROTATION_270 -> 270
                    else -> 0
                }
                trial = Camera2PrivateTrial(
                    context.applicationContext, surface, rotation, Camera2ComparisonMode.PRIVATE_4000,
                    integratedCamera = FastCameraTarget(cameraId, nativeJpeg), integratedClosed = ::notifyClosed,
                ) { update ->
                    if (!closing) {
                        geometry = update.previewGeometry
                        textureView.applyCamera2Preview(geometry)
                        onReady(update.state == PrivateTrialState.READY)
                    }
                }.also { it.start() }
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                trial?.restorePreviewBufferSize()
                textureView.applyCamera2Preview(geometry)
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                close()
                return true
            }
        }
    }

    override fun changeZoom(ratio: Float, result: (Boolean) -> Unit) {
        val active = trial
        if (closing || active == null) context.mainExecutor.execute { result(false) }
        else active.changeZoom(ratio, result)
    }

    override fun capture(target: File, phoneDegrees: Int, result: (Boolean) -> Unit) {
        val active = trial
        if (closing || active == null) result(false) else active.captureTo(target, phoneDegrees, result)
    }

    override fun close() {
        if (closing) return
        closing = true
        val active = trial
        if (active == null) notifyClosed() else active.close()
    }
}
