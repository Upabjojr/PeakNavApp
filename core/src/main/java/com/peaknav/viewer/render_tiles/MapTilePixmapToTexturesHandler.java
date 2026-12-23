package com.peaknav.viewer.render_tiles;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.utils.TimeUtils;
import com.peaknav.viewer.tiles.MapTile;

import java.util.Queue;
import java.util.concurrent.LinkedBlockingQueue;

public class MapTilePixmapToTexturesHandler {

    /**
     * Render-thread time one frame may spend turning drawn tile layers into textures.
     *
     * <p>Without a limit every queued layer was uploaded in the same frame. When satellite and road
     * layers for many tiles finish together, that is dozens of mip-mapped uploads of up to 1024²
     * texels, which on a slow phone held the render thread for seconds and got the app reported as
     * not responding (Play Console trace from 1.3.3, caught in glTexImage2D inside this loop).
     */
    static final long FRAME_BUDGET_NANOS = 8_000_000L;

    /** One entry per drawn layer: {@link MapTile#setTexturePixmap} queues the tile once per layer. */
    private final Queue<MapTile> mapTilesRequiringTextureDrawing = new LinkedBlockingQueue<>();

    private volatile boolean unbudgeted;

    public MapTilePixmapToTexturesHandler() {
    }

    /**
     * Uploads every queued layer in the frame it is found, as before the budget existed. For the
     * headless renderer: it captures finished frames rather than keeping a screen responsive, and
     * on a software GL it draws only a few frames a second, so a per-frame budget made the layers
     * trickle in more slowly than its wait for a settled view allows.
     */
    public void setUnbudgeted(boolean unbudgeted) {
        this.unbudgeted = unbudgeted;
    }

    /**
     * Uploads queued layers until the queue is empty or the frame's budget is spent; always at
     * least one, so the queue keeps moving however slow the phone is. Leftovers wait for the next
     * frame, which is asked for here because the app does not render continuously.
     */
    public void renderTextureJoinerAllTiles() {
        long start = TimeUtils.nanoTime();
        MapTile mapTile;
        while ((mapTile = mapTilesRequiringTextureDrawing.poll()) != null) {
            mapTile.renderOnePixmapToTexture();
            if (!unbudgeted && TimeUtils.nanoTime() - start >= FRAME_BUDGET_NANOS) {
                break;
            }
        }
        if (!mapTilesRequiringTextureDrawing.isEmpty() && Gdx.graphics != null) {
            Gdx.graphics.requestRendering();
        }
    }

    public void addMapTileToQueue(MapTile mapTile) {
        mapTilesRequiringTextureDrawing.add(mapTile);
    }

    /**
     * Tile layers whose freshly drawn pixmaps are still waiting to become GL textures.
     *
     * <p>A layer counts as "drawn" the moment its pixmap exists, but it is not on screen until the
     * render thread joins it into a texture here. A capture taken in between shows the tile without
     * that layer — roads and paths in particular, since they are the last to arrive.
     */
    public int pendingTextureJoins() {
        return mapTilesRequiringTextureDrawing.size();
    }
}
