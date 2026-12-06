package cz.craftplan.app

/** One contact owns one draft. Preview is transient; completing consumes the draft once.
 * The view cancels on pointer changes, pinch, cancellation, or leaving the editor. */
internal class EditorShapeDrag(
    private val geometry: PhotoShapeGeometry,
    private val operation: Operation,
    private val press: Contact,
    private val touchSlop: Float,
) {
    internal data class Contact(val screen: EditorPoint, val photo: PhotoAnchor)
    internal data class Preview(val outline: ShapeOutline, val loupeAnchor: PhotoAnchor?)

    internal sealed interface Operation {
        data class Draw(val kind: ShapeKind) : Operation
        data class Resize(val kind: ShapeKind, val initial: ShapeOutline, val corner: ShapeCorner) : Operation
        data class Move(val initial: ShapeOutline) : Operation
    }

    private var closed = false

    init {
        require(touchSlop.isFinite() && touchSlop >= 0f)
    }

    fun preview(contact: Contact): Preview? {
        if (closed) return null
        val distance = contact.screen.distanceTo(press.screen)
        if (!distance.isFinite() || distance <= touchSlop) return null
        return when (val edit = operation) {
            is Operation.Draw -> geometry.outline(edit.kind, press.photo, contact.photo)?.let { Preview(it, null) }
            is Operation.Move -> edit.initial.translate(contact.photo.u - press.photo.u, contact.photo.v - press.photo.v)
                ?.takeUnless { it == edit.initial }?.let { Preview(it, null) }
            is Operation.Resize -> {
                // Add contact delta to the handle's actual position, so touching
                // the edge of its hit area never makes the corner jump to the finger.
                val corner = edit.initial.corner(edit.corner)
                val u = (corner.u.toDouble() + contact.photo.u - press.photo.u).toFloat()
                val v = (corner.v.toDouble() + contact.photo.v - press.photo.v).toFloat()
                if (!u.isFinite() || !v.isFinite()) return null
                val dragged = PhotoAnchor(u, v)
                val changed = geometry.resize(edit.kind, edit.initial, edit.corner, dragged)
                    ?.takeUnless { it == edit.initial } ?: return null
                // The displayed handle can follow a constrained square corner,
                // or cross one/both axes relative to the fixed opposite corner.
                val fixed = edit.initial.corner(ShapeCorner.entries[(edit.corner.ordinal + 2) % 4])
                val moved = PhotoAnchor(
                    if (dragged.u < fixed.u) changed.topLeft.u else changed.bottomRight.u,
                    if (dragged.v < fixed.v) changed.topLeft.v else changed.bottomRight.v,
                )
                Preview(changed, moved)
            }
        }
    }

    fun complete(contact: Contact): ShapeOutline? = preview(contact)?.outline.also { cancel() }

    fun cancel() {
        closed = true
    }
}
