package cz.craftplan.app

import org.junit.Assert.*
import org.junit.Test

class EditorShapeDragTest {
    private val geometry = PhotoShapeGeometry(1600, 800)
    private val press = contact(10f, 20f, 0.25f, 0.25f)
    private val release = contact(50f, 60f, 0.75f, 0.75f)
    private val original = requireNotNull(geometry.outline(ShapeKind.RECTANGLE, press.photo, release.photo))

    @Test fun drawingPreviewsButFinishesAtMostOnce() {
        val drag = begin(EditorShapeDrag.Operation.Draw(ShapeKind.RECTANGLE))
        assertEquals(original, drag.preview(release)?.outline)
        assertEquals(original, drag.complete(release))
        assertNull(drag.preview(release))
        assertNull(drag.complete(release))
    }

    @Test fun canceledOrTinyMotionDoesNotCreateShape() {
        val drag = begin(EditorShapeDrag.Operation.Draw(ShapeKind.RECTANGLE))
        assertNull(drag.complete(contact(12f, 20f, 0.75f, 0.75f)))
        assertNull(drag.complete(release))
        val interrupted = begin(EditorShapeDrag.Operation.Draw(ShapeKind.RECTANGLE))
        assertNotNull(interrupted.preview(release))
        interrupted.cancel()
        assertNull(interrupted.complete(release))
    }

    @Test fun movingWholeShapeKeepsOriginalAndHasNoLoupe() {
        val drag = begin(EditorShapeDrag.Operation.Move(original))
        assertNull(drag.preview(press))
        val preview = requireNotNull(drag.preview(release))
        assertEquals(PhotoAnchor(0.75f, 0.75f), preview.outline.topLeft)
        assertEquals(PhotoAnchor(1.25f, 1.25f), preview.outline.bottomRight)
        assertNull(preview.loupeAnchor)
        assertEquals(press.photo, original.topLeft)
    }

    @Test fun resizeAppliesDeltaEvenWhenContactBeganBesideHandle() {
        val drag = begin(EditorShapeDrag.Operation.Resize(ShapeKind.RECTANGLE, original, ShapeCorner.TOP_RIGHT))
        val preview = requireNotNull(drag.preview(contact(50f, 15f, 0.375f, 0.125f)))
        assertEquals(PhotoAnchor(0.25f, 0.75f), preview.outline.corner(ShapeCorner.BOTTOM_LEFT))
        assertEquals(PhotoAnchor(0.875f, 0.125f), preview.loupeAnchor)
    }

    @Test fun squareLoupeFollowsTheActualHandleAfterCrossingAnAxis() {
        val topLeft = PhotoAnchor(0.25f, 0.25f)
        val bottomRight = PhotoAnchor(0.5f, 0.75f)
        val square = requireNotNull(geometry.outline(ShapeKind.SQUARE, topLeft, bottomRight))
        val drag = begin(EditorShapeDrag.Operation.Resize(ShapeKind.SQUARE, square, ShapeCorner.TOP_LEFT))
        val preview = requireNotNull(drag.preview(contact(60f, 12f, 0.75f, 0.375f)))
        assertEquals(bottomRight, preview.outline.corner(ShapeCorner.BOTTOM_LEFT))
        assertEquals(PhotoAnchor(0.75f, 0.25f), preview.loupeAnchor)
    }

    private fun begin(operation: EditorShapeDrag.Operation) = EditorShapeDrag(geometry, operation, press, 5f)
    private fun contact(x: Float, y: Float, u: Float, v: Float) = EditorShapeDrag.Contact(EditorPoint(x, y), PhotoAnchor(u, v))
}
