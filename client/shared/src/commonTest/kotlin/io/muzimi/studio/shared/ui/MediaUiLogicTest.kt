package io.muzimi.studio.shared.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MediaUiLogicTest {
    @Test
    fun draftThumbnailQueryOnlyAppliesToDraftStaticGrid() {
        val draftStatic = "/api/v1/media/drafts/cat_rain/preview_grid.png"
        assertEquals("$draftStatic?thumb=320", draftStaticThumbUrl(draftStatic, 320))
        assertEquals("$draftStatic?thumb=640", draftStaticThumbUrl(draftStatic, 640))

        val existingQuery = "$draftStatic?rev=2"
        assertEquals("$draftStatic?rev=2&thumb=640", draftStaticThumbUrl(existingQuery, 640))
        assertEquals("$draftStatic?thumb=640", draftStaticThumbUrl("$draftStatic?thumb=640", 640))

        val animated = "/api/v1/media/drafts/cat_rain/preview_grid.mp4"
        assertEquals(animated, draftStaticThumbUrl(animated, 320))
        val markdown = "/api/v1/media/drafts/cat_rain/post_draft.md"
        assertEquals(markdown, draftStaticThumbUrl(markdown, 320))
        val publication = "/api/v1/publications/pub123/media/0"
        assertEquals(publication, draftStaticThumbUrl(publication, 320))
        val legacySticker = "/api/v1/media/stickers/1?kind=keyframe"
        assertEquals(legacySticker, draftStaticThumbUrl(legacySticker, 320))
        val unprefixed = "https://studio.example/api/v1/media/drafts/cat_rain/preview_grid.png"
        assertEquals("$unprefixed?thumb=320", draftStaticThumbUrl(unprefixed, 320))
        assertEquals(null, draftStaticThumbUrl(null, 320))
    }

    @Test
    fun publicationMediaTypeRoutesAnimatedToVideoPath() {
        assertTrue(publicationMediaIsAnimated("animated"))
        assertTrue(publicationMediaIsAnimated("VIDEO"))
        assertTrue(publicationMediaIsAnimated(" mp4 "))
        assertFalse(publicationMediaIsAnimated("static"))
        assertFalse(publicationMediaIsAnimated("text"))
        assertFalse(publicationMediaIsAnimated("unknown"))
        assertFalse(publicationMediaIsAnimated(""))
    }
}
