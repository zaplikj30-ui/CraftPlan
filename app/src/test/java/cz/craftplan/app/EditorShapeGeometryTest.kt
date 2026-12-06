package cz.craftplan.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EditorShapeGeometryTest {
    private val landscape = PhotoShapeGeometry(1600, 800)
    private val a = PhotoAnchor(0.5f, 0.5f)

    @Test fun freeRectangleNormalizesDragInAnyDirection() {
        val b = PhotoAnchor(0.75f, 0.25f)
        val expected = listOf(PhotoAnchor(0.5f, 0.25f), b, PhotoAnchor(0.75f, 0.5f), a)
        assertEquals(expected, landscape.outline(ShapeKind.RECTANGLE, a, b)?.corners)
        assertEquals(expected, landscape.outline(ShapeKind.RECTANGLE, b, a)?.corners)
    }

    @Test fun squareUsesRasterAspectRatioNotEqualNormalizedCoordinates() {
        val square = requireNotNull(landscape.outline(ShapeKind.SQUARE, a, PhotoAnchor(0.75f, 0.625f)))
        assertEquals(PhotoAnchor(0.75f, 1f), square.bottomRight)
        val portrait = PhotoShapeGeometry(800, 1600)
        val other = requireNotNull(portrait.outline(ShapeKind.SQUARE, a, PhotoAnchor(0.25f, 0.375f)))
        assertEquals(PhotoAnchor(0.25f, 0.375f), other.topLeft)
    }

    @Test fun squareKeepsDragQuadrantAndCanExtendOffPhoto() {
        val square = requireNotNull(landscape.outline(ShapeKind.SQUARE, a, PhotoAnchor(0f, 0.25f)))
        assertEquals(PhotoAnchor(0f, -0.5f), square.topLeft)
        assertEquals(a, square.bottomRight)
    }

    @Test fun tapOrCollapsedGeometryDoesNotProduceAShape() {
        assertNull(landscape.outline(ShapeKind.RECTANGLE, a, a))
        assertNull(landscape.outline(ShapeKind.SQUARE, a, a))
        assertNull(landscape.outline(ShapeKind.RECTANGLE, a, PhotoAnchor(a.u, 0.7f)))
        assertNull(landscape.outline(ShapeKind.SQUARE, a, PhotoAnchor(a.u, 0.7f)))
        assertNull(landscape.outline(ShapeKind.SQUARE, a, PhotoAnchor(Float.MAX_VALUE, 1f)))
    }

    @Test fun resizingKeepsOppositeCornerAndDoesNotMutateOriginal() {
        val original = requireNotNull(landscape.outline(ShapeKind.RECTANGLE, a, PhotoAnchor(1f, 1f)))
        val changed = landscape.resize(ShapeKind.RECTANGLE, original, ShapeCorner.TOP_RIGHT, PhotoAnchor(0.75f, 0f))
        assertEquals(PhotoAnchor(a.u, 1f), changed?.corner(ShapeCorner.BOTTOM_LEFT))
        assertEquals(PhotoAnchor(0.75f, 0f), changed?.corner(ShapeCorner.TOP_RIGHT))
        assertEquals(PhotoAnchor(1f, a.v), original.corner(ShapeCorner.TOP_RIGHT))
    }

    @Test fun translationMovesAllCornersWithoutClippingOrChangingDimensions() {
        val original = requireNotNull(landscape.outline(ShapeKind.RECTANGLE, a, PhotoAnchor(1f, 1f)))
        val moved = original.translate(0.75f, -1.25f)
        assertEquals(PhotoAnchor(1.25f, -0.75f), moved?.topLeft)
        assertEquals(PhotoAnchor(1.75f, -0.25f), moved?.bottomRight)
        assertNull(original.translate(Float.NaN, 0f))
    }
}
