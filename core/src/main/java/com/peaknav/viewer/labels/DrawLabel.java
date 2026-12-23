package com.peaknav.viewer.labels;


import static com.peaknav.utils.PeakNavUtils.getC;
import static com.peaknav.utils.PreferencesManager.P;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.graphics.Color;
import com.badlogic.gdx.graphics.g2d.BitmapFont;
import com.badlogic.gdx.graphics.g2d.GlyphLayout;
import com.badlogic.gdx.graphics.g2d.SpriteBatch;
import com.badlogic.gdx.graphics.glutils.ShapeRenderer;
import com.badlogic.gdx.math.Polygon;
import com.badlogic.gdx.math.Vector3;
import com.badlogic.gdx.utils.Align;

import java.util.concurrent.locks.ReentrantLock;

import com.peaknav.viewer.screens.MapViewerScreen;

public class DrawLabel {
    // TODO: remove this class?
    private final MapViewerScreen mapViewerScreen;
    public final DrawLabelCategory drawLabelCategory;
    private volatile float screenLabelY;
    /**
     * Built lazily on the render thread by {@link #drawOnSpriteBatch}, never in the constructor.
     * GlyphLayout shares one static, non thread safe GlyphRun pool across the whole process, and
     * labels are constructed on the POI loading thread while the render thread lays out scene2d
     * widgets; both using that pool at once produced a run full of nulls and crashed the app.
     * Sizes come from {@link LabelTextMeasure} instead, which is safe from any thread.
     */
    private GlyphLayout glyphLayoutSmall;
    private GlyphLayout glyphLayoutMedium;
    /** The text the two layouts above were built from; render thread only. */
    private String layoutText;
    private volatile String text;
    private final Color textColor;
    private volatile float textWidthSmall, textHeightSmall;
    private volatile float textWidthMedium, textHeightMedium;

    /**
     * Bumped whenever something the label text is built from changes for every label at
     * once - the unit system, which turns "2145 m" into "7037 ft". Each label remembers the
     * value it measured its text at and rebuilds on the next use when it moved on; comparing
     * one int per label per frame is the whole cost while nothing changes.
     */
    private static volatile int textGeneration = 0;
    private volatile int builtTextGeneration = -1;

    /** Every label re-reads its text before it is next measured or drawn. */
    public static void invalidateAllTexts() {
        textGeneration++;
    }

    /** The text this label shows now, e.g. "Monte Cengledino - 2145 m". */
    public String getDisplayedText() {
        refreshTextIfStale();
        return text;
    }

    /**
     * Re-reads and re-measures the text when it has gone stale. Safe from any thread: the
     * measurements come from {@link LabelTextMeasure}, and the glyph layouts are left to the
     * render thread, which rebuilds them when they no longer match {@link #text}.
     */
    private void refreshTextIfStale() {
        int generation = textGeneration;
        if (builtTextGeneration == generation) {
            return;
        }
        String newText = getText();
        measure(newText);
        text = newText;
        builtTextGeneration = generation;
    }
    public volatile float invRotUpperLeftGlyphX, invRotUpperLeftGlyphY;
    private volatile float screenPoiX, screenPoiY;
    // public final Vector3 position3D = new Vector3();
    public volatile boolean hiddenByMountains;
    // public volatile boolean hidden;
    public volatile boolean hiddenBehind;
    public volatile boolean hiddenByLabel;
    private final Polygon polygon = new Polygon(new float[8]);
    public final ReentrantLock lock = new ReentrantLock();
    public final PoiObject poiObject;
    private static final float heightScaleY = 0.2f;
    private float rectangleHeight = 0f;
    private float rectangleWidth = 0f;

    /** Render thread only: builds the GlyphLayout on first use. */
    public void drawOnSpriteBatch(SpriteBatch spriteBatch) {
        refreshTextIfStale();
        String text = this.text;
        if (platformText) {
            // A picture drawn by the platform, its baseline where the app's font would put it:
            // libGDX draws text from the top of the capitals, a cap height above the baseline.
            boolean large = P.getViewLargeFonts();
            com.peaknav.viewer.widgets.FontSpecs.Spec spec = large
                    ? com.peaknav.viewer.widgets.FontSpecs.MEDIUM : com.peaknav.viewer.widgets.FontSpecs.SMALL;
            float size = getC().styleSingleton.textPixelSize(spec);
            // The colour the app's font would show: its baked colour, tinted as the label is.
            platformColor.set(spec.color()).mul(textColor);
            PlatformLabelTextures.draw(spriteBatch, text, size, platformColor,
                    invRotUpperLeftGlyphX, invRotUpperLeftGlyphY - getCurrentTextHeight());
            return;
        }
        if (!text.equals(layoutText)) {
            // The text changed under the layouts (see textGeneration): lay both out afresh.
            glyphLayoutSmall = null;
            glyphLayoutMedium = null;
            layoutText = text;
        }
        BitmapFont bitmapFont = getDrawLabelFont();
        boolean large = P.getViewLargeFonts();
        GlyphLayout layout = large ? glyphLayoutMedium : glyphLayoutSmall;
        if (layout == null) {
            layout = new GlyphLayout(
                    bitmapFont, text, textColor, mapViewerScreen.targetWidth, Align.left, false);
            if (large) {
                glyphLayoutMedium = layout;
            } else {
                glyphLayoutSmall = layout;
            }
        }
        bitmapFont.draw(spriteBatch, layout, invRotUpperLeftGlyphX, invRotUpperLeftGlyphY);
    }

    private float getCurrentTextWidth() {
        refreshTextIfStale();
        return P.getViewLargeFonts() ? textWidthMedium : textWidthSmall;
    }

    private float getCurrentTextHeight() {
        refreshTextIfStale();
        return P.getViewLargeFonts() ? textHeightMedium : textHeightSmall;
    }

    public boolean isVisible() {
        return isVisibleByPreferences() && (!hiddenByMountains) &&
                (!hiddenBehind) &&
                (!hiddenByLabel);
    }

    public boolean isVisibleIgnoreCameraOrientation() {
        return isVisibleByPreferences() && (!hiddenByMountains) &&
                (!hiddenByLabel);
    }

    public boolean isVisibleByMountains() {
        return isVisibleByPreferences() && (!hiddenByMountains);
    }

    /** Border thickness as a share of the label height, so it scales with the font size. */
    private static final float OUTLINE_HEIGHT_FRACTION = 0.11f;
    private static final float OUTLINE_MIN_PIXELS = 2f;

    /**
     * The border's corners while a plate is drawn. One for every label: plates are drawn on the
     * render thread only, one at a time. It was an array per label, 3 MB over the labels of a
     * wide view (#164).
     */
    private static final float[] outlineVertices = new float[8];

    /** Render thread only (see {@link #outlineVertices}). */
    public void drawRectangle(ShapeRenderer shapeRenderer) {
        if (polygon == null)
            return;
        float[] vertices = polygon.getTransformedVertices();

        // Border first, as a slightly larger quad behind the fill. Without it a label is only as
        // visible as its fill, and no fill light enough to carry black text can separate itself
        // from sky or snow.
        float width = Math.max(OUTLINE_MIN_PIXELS, rectangleHeight * OUTLINE_HEIGHT_FRACTION);
        expandQuad(vertices, width, outlineVertices);
        shapeRenderer.setColor(DrawLabelCategory.getOutlineColor());
        drawQuad(shapeRenderer, outlineVertices);

        shapeRenderer.setColor(drawLabelCategory.getBackgroundColor());
        drawQuad(shapeRenderer, vertices);

        shapeRenderer.setColor(Color.RED);
    }

    /**
     * Pushes each corner of the (rotated) label rectangle outwards by {@code width}, along the
     * rectangle's own axes so the border comes out an even thickness all the way round.
     */
    private void expandQuad(float[] vertices, float width, float[] out) {
        float ux = drawLabelCategory.rotationAngleCos * width;
        float uy = drawLabelCategory.rotationAngleSin * width;
        float vx = -drawLabelCategory.rotationAngleSin * width;
        float vy = drawLabelCategory.rotationAngleCos * width;

        // Vertex order is (min,min) (max,min) (max,max) (min,max); see
        // updateLabelPolygonCoordinates.
        out[0] = vertices[0] - ux - vx;   out[1] = vertices[1] - uy - vy;
        out[2] = vertices[2] + ux - vx;   out[3] = vertices[3] + uy - vy;
        out[4] = vertices[4] + ux + vx;   out[5] = vertices[5] + uy + vy;
        out[6] = vertices[6] - ux + vx;   out[7] = vertices[7] - uy + vy;
    }

    private static void drawQuad(ShapeRenderer shapeRenderer, float[] v) {
        shapeRenderer.triangle(v[0], v[1], v[2], v[3], v[4], v[5]);
        shapeRenderer.triangle(v[4], v[5], v[6], v[7], v[0], v[1]);
    }

    public DrawLabel(DrawLabelCategory drawLabelCategory, PoiObject poiObject) {
        this.poiObject = poiObject;
        this.drawLabelCategory = drawLabelCategory;
        this.mapViewerScreen = getC().getMapViewerScreen();

        updatePosition(poiObject.getPosition3D(SCRATCH.get()));

        String text = this.getText();
        Color color = this.drawLabelCategory.getTextColor();

        this.text = text;
        this.layoutText = text;
        this.builtTextGeneration = textGeneration;
        this.textColor = color;
        // Measured rather than laid out: this constructor runs on the POI loading thread.
        measure(text);
    }

    /**
     * Whether the text is drawn by the platform ({@link LabelTextRasterizer}): it has characters
     * the app's fonts have no glyph for - a name kept in its own script for a reader of it
     * (LabelScripts) - and the platform can draw them.
     */
    private volatile boolean platformText;
    private final Color platformColor = new Color();

    /**
     * Measures the text at both label sizes, safely from any thread: through the app's fonts
     * (LabelTextMeasure), or the platform's for a text they cannot draw. The height is the
     * app's font's in both cases, so every label's plate is the same height.
     */
    private void measure(String newText) {
        BitmapFont bitmapFontMedium = getC().styleSingleton.getBitmapFontMedium();
        BitmapFont bitmapFontSmall = getC().styleSingleton.getBitmapFontSmall();
        LabelTextRasterizer rasterizer = LabelTextRasterizers.get();
        boolean platform = rasterizer != null
                && com.peaknav.utils.FontCharacters.containsUnrenderable(newText)
                && rasterizer.canDraw(newText);
        if (platform) {
            textWidthMedium = rasterizer.width(newText,
                    getC().styleSingleton.textPixelSize(com.peaknav.viewer.widgets.FontSpecs.MEDIUM));
            textWidthSmall = rasterizer.width(newText,
                    getC().styleSingleton.textPixelSize(com.peaknav.viewer.widgets.FontSpecs.SMALL));
        } else {
            textWidthMedium = LabelTextMeasure.width(bitmapFontMedium, newText);
            textWidthSmall = LabelTextMeasure.width(bitmapFontSmall, newText);
        }
        textHeightMedium = LabelTextMeasure.height(bitmapFontMedium);
        textHeightSmall = LabelTextMeasure.height(bitmapFontSmall);
        platformText = platform;
    }


    public boolean equals(Object other) {
        if (!(other instanceof DrawLabel)) {
            return false;
        }
        DrawLabel dl = (DrawLabel) other;
        return dl.getText().equals(getText()); // && dl.labelX == labelX && dl.labelY == labelY;
    }

    private String getText() {
        return drawLabelCategory.getTextFromDrawLabel(poiObject);
    }

    /**
     * A scratch vector for each thread. Each label had five of its own, 9.5 MB over the labels
     * of a wide view (#164); they could not simply be shared, since the render thread and the
     * visibility worker work on labels at the same time (see {@link #updatePosition()}). One per
     * thread keeps them apart as well. An anonymous subclass, as in Visibility and ImpactPixmap,
     * rather than ThreadLocal.withInitial.
     */
    private static final ThreadLocal<Vector3> SCRATCH = new ThreadLocal<Vector3>() {
        @Override
        protected Vector3 initialValue() {
            return new Vector3();
        }
    };

    /**
     * Under the label's own lock, as the polygon's rebuild is: the render thread (moving camera)
     * and the visibility worker call this on the same label at once, under locks of their own,
     * and shared the label's scratch vectors - one set the projected position while the other
     * read it back, and a label jumped to the corner of the screen, or was placed by the
     * overlap pass on the wrong shape. The scratch is now each thread's own.
     */
    public void updatePosition() {
        lock.lock();
        try {
            updatePosition(poiObject.getPosition3D(SCRATCH.get()));
            updateLabelPolygonCoordinates();
        } finally {
            lock.unlock();
        }
    }

    /** Projects {@code position}, a scratch vector of the calling thread's, in place. */
    private void updatePosition(Vector3 position) {
        try {
            // TODO: camera lock?
            mapViewerScreen.cam.project(position);
        } catch (NullPointerException nullPointerException) {
            return;
        }
        screenPoiX = position.x;
        screenPoiY = position.y;
        screenLabelY = Math.max(
                getCategoryScreenLabelY(),
                screenPoiY + drawLabelCategory.shiftLabelY);
        updateHiddenBehindCamera();
    }

    public void updateHiddenBehindCamera() {
        hiddenBehind = poiObject.isBehind(mapViewerScreen.cam.position, mapViewerScreen.cam.direction);
    }

    private float getCategoryScreenLabelY() {
        switch (drawLabelCategory) {
            case PEAK:
                return Gdx.graphics.getHeight()*0.6f;
            case ALPINE_HUT:
                return Gdx.graphics.getHeight()*0.34f;
        }
        return Gdx.graphics.getHeight()*0.4f;
    }

    public void updateGlyphData(final LabelOverlapIndex indexFront, final LabelOverlapIndex indexBack) {
        // Labels behind the camera are kept in their own index: they are never on screen at the
        // same time as the ones in front, so they must not hide each other across that split.
        LabelOverlapIndex index = this.hiddenBehind ? indexBack : indexFront;
        hiddenByLabel = !index.tryPlace(polygon);
    }

    public void updateLabelPolygonCoordinates() {
        lock.lock();
        try {
            rebuildPolygon();
        } finally {
            lock.unlock();
        }
    }

    private void rebuildPolygon() {
        float textHeight = getCurrentTextHeight();

        rectangleHeight = 1.3f * textHeight;
        float deltaW = textHeight * heightScaleY;

        rectangleWidth = getCurrentTextWidth();
        float rwp2 = rectangleWidth +2*deltaW;

        float[] polyVerts = polygon.getVertices();
        polyVerts[0] = -deltaW;
        polyVerts[1] = -deltaW;
        polyVerts[2] = rwp2;
        polyVerts[3] = -deltaW;
        polyVerts[4] = rwp2;
        polyVerts[5] = rectangleHeight + 1.5f*deltaW;
        polyVerts[6] = -deltaW;
        polyVerts[7] = rectangleHeight + 1.5f*deltaW;

        polygon.setPosition(0, 0);
        polygon.setRotation(0);

        polygon.rotate(drawLabelCategory.rotationAngle);
        polygon.translate(this.screenPoiX, this.screenLabelY);

        correctionForOutOfScreen();

        float rectUpperLeftX = this.screenPoiX - textHeight * drawLabelCategory.rotationAngleSin;
        float rectUpperLeftY = this.screenLabelY + rectangleHeight * drawLabelCategory.rotationAngleCos;

        float invRotUpperLeftX = drawLabelCategory.rotationAngleCos * rectUpperLeftX + drawLabelCategory.rotationAngleSin * rectUpperLeftY;
        float invRotUpperLeftY = -drawLabelCategory.rotationAngleSin * rectUpperLeftX + drawLabelCategory.rotationAngleCos * rectUpperLeftY;

        this.invRotUpperLeftGlyphX = invRotUpperLeftX;
        this.invRotUpperLeftGlyphY = invRotUpperLeftY;
    }

    private void correctionForOutOfScreen() {
        // float[] verts = polygon.getTransformedVertices();
        float maxX = screenPoiX + rectangleWidth*drawLabelCategory.rotationAngleCos; // verts[2];
        float maxY = screenLabelY + rectangleHeight*drawLabelCategory.rotationAngleCos + rectangleWidth*drawLabelCategory.rotationAngleSin; // verts[5];
        if (screenPoiX > Gdx.graphics.getWidth()) {
            // hiddenBehind = true;
        }
        if (maxY > Gdx.graphics.getHeight()) {
            float diffY = maxY - Gdx.graphics.getHeight();
            if (diffY < screenLabelY - screenPoiY) {
                screenLabelY -= diffY;
                polygon.translate(0, -diffY);
            } else {
                // hiddenBehind = true;
            }
        }
    }

    private static BitmapFont getDrawLabelFont() {
        if (P.getViewLargeFonts()) {
            return getC().styleSingleton.getBitmapFontMedium();
        } else {
            return getC().styleSingleton.getBitmapFontSmall();
        }
    }

    public boolean isVisibleByPreferences() {
        return isVisibleByPreferences(drawLabelCategory);
    }

    /** Whether labels of this kind are switched on. */
    public static boolean isVisibleByPreferences(DrawLabelCategory drawLabelCategory) {
        switch (drawLabelCategory) {
            case PEAK:
                return P.isPeakVisible();
            case PISTE:
                return P.getPisteVisible();
            case PLACE:
                return P.isVisiblePlaceNames();
            case ALPINE_HUT:
                return P.isVisibleAlpineHuts();
            default:
                return true;
        }
    }

    public void dispose() {
    }

    /**
     * Whether a point on the screen (pixels, y up) falls on the label's plate, or within
     * {@code slack} pixels of it all round - a fingertip is wider than the plate is tall.
     */
    public boolean plateContains(float x, float y, float slack) {
        lock.lock();
        try {
            float[] v = polygon.getTransformedVertices();
            // Into the plate's own frame: along its text, and across it. Vertices go (min,min)
            // (max,min) (max,max) (min,max); see updateLabelPolygonCoordinates.
            float cos = drawLabelCategory.rotationAngleCos, sin = drawLabelCategory.rotationAngleSin;
            float dx = x - v[0], dy = y - v[1];
            float along = dx * cos + dy * sin;
            float across = -dx * sin + dy * cos;
            float length = (v[2] - v[0]) * cos + (v[3] - v[1]) * sin;
            float height = -(v[6] - v[0]) * sin + (v[7] - v[1]) * cos;
            return along >= -slack && along <= length + slack && across >= -slack && across <= height + slack;
        } finally {
            lock.unlock();
        }
    }

    public float getScreenLabelY() {
        return screenLabelY;
    }

    public float getScreenPoiX() {
        return screenPoiX;
    }

    public float getScreenPoiY() {
        return screenPoiY;
    }

    public void resetVisibility() {
        hiddenBehind = false;
        hiddenByLabel = false;
        hiddenByMountains = false;
    }
}
