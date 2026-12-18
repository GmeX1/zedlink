package dev.zedlink.app

import android.media.ExifInterface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageAttachmentsTest {
    @Test fun mapsExifOrientationsToExpectedTransforms() {
        assertTrue(exifTransformFor(ExifInterface.ORIENTATION_NORMAL).isIdentity)
        assertTrue(exifTransformFor(ExifInterface.ORIENTATION_UNDEFINED).isIdentity)
        assertEquals(ExifTransform(90f), exifTransformFor(ExifInterface.ORIENTATION_ROTATE_90))
        assertEquals(ExifTransform(180f), exifTransformFor(ExifInterface.ORIENTATION_ROTATE_180))
        assertEquals(ExifTransform(270f), exifTransformFor(ExifInterface.ORIENTATION_ROTATE_270))
        assertEquals(ExifTransform(0f, scaleX = -1f, scaleY = 1f), exifTransformFor(ExifInterface.ORIENTATION_FLIP_HORIZONTAL))
        assertEquals(ExifTransform(0f, scaleX = 1f, scaleY = -1f), exifTransformFor(ExifInterface.ORIENTATION_FLIP_VERTICAL))
        assertEquals(ExifTransform(270f, scaleX = -1f, scaleY = 1f), exifTransformFor(ExifInterface.ORIENTATION_TRANSPOSE))
        assertEquals(ExifTransform(90f, scaleX = -1f, scaleY = 1f), exifTransformFor(ExifInterface.ORIENTATION_TRANSVERSE))
        assertFalse(exifTransformFor(ExifInterface.ORIENTATION_ROTATE_90).isIdentity)
    }

    @Test fun scalesLargeDimensionsPreservingAspectRatio() {
        assertEquals(800 to 600, scaledDimensions(800, 600, 1600))
        assertEquals(1600 to 1200, scaledDimensions(4000, 3000, 1600))
        assertEquals(1200 to 1600, scaledDimensions(3000, 4000, 1600))
        assertEquals(1 to 1, scaledDimensions(0, 0, 1600))
    }
}
