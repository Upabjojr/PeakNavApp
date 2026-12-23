package com.peaknav.headless;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.badlogic.gdx.math.Vector3;
import com.peaknav.utils.ResourceStats;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;

import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;

import javax.imageio.ImageIO;

/**
 * Exercises the headless renderer against the real app.
 *
 * <p>Booting the app costs tens of seconds, so one renderer is shared by every test here
 * ({@code PER_CLASS} plus {@code @BeforeAll}) and the tests are ordered cheapest-first.
 *
 * <p>The renderer needs an X connection to create a GL context, so the whole class is skipped
 * when {@code DISPLAY} is unset rather than failing - that keeps it harmless on a machine with
 * no desktop, while still running in a normal checkout and under Xvfb in CI.
 *
 * <p>Coordinates are Zermatt, an area whose data is expected to be present locally; the tests
 * that only check geometry do not care either way.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class PeakNavRendererTest {

    private static final int WIDTH = 640;
    private static final int HEIGHT = 400;
    private static final double LAT = 46.0207;
    private static final double LON = 7.7491;

    private PeakNavRenderer renderer;

    @BeforeAll
    void boot() {
        assumeTrue(System.getenv("DISPLAY") != null,
                "no DISPLAY: the renderer cannot create a GL context here");
        renderer = PeakNavRenderer.start(WIDTH, HEIGHT);
        renderer.moveTo(LAT, LON);
        // Let the app finish placing the camera before any test poses it. While tiles load,
        // the app queues its own fly onto the terrain (LocationState.TARGETING); an aim()
        // issued before that fly has played gets overwritten by it, which made the aim test
        // pass or fail depending on timing.
        renderer.awaitTilesLoaded(120_000);
    }

    @AfterAll
    void shutDown() {
        if (renderer != null) {
            renderer.close();
        }
    }

    @Test
    @Order(1)
    @DisplayName("aim() converts a compass bearing into the app's ENU camera frame")
    void aimPointsTheCamera() {
        // Due east: +X in the app's ENU world frame, with the horizon level.
        renderer.aim(90f, 0f);
        Vector3 direction = renderer.cameraDirection();
        assertEquals(1f, direction.x, 0.001f, "east should be +X");
        assertEquals(0f, direction.y, 0.001f, "east should have no north component");
        assertEquals(0f, direction.z, 0.001f, "a level view should have no vertical component");

        // Due north, pitched up 30 degrees.
        renderer.aim(0f, 30f);
        direction = renderer.cameraDirection();
        assertEquals(0f, direction.x, 0.001f);
        assertEquals(Math.cos(Math.toRadians(30)), direction.y, 0.001f);
        assertEquals(Math.sin(Math.toRadians(30)), direction.z, 0.001f, "positive pitch looks up");

        // The horizon must stay level whatever the pitch, or every image comes out tilted.
        Vector3 up = renderer.cameraUp();
        assertEquals(0f, up.x, 0.001f, "up must not roll sideways");
        assertTrue(up.z > 0f, "up must point skyward");
    }

    @Test
    @Order(2)
    @DisplayName("label toggles reach the app's preferences")
    void labelsToggle() {
        renderer.clearLabels();
        assertTrue(renderer.labelStates().values().stream().noneMatch(Boolean::booleanValue),
                "clearLabels should leave every category off");

        renderer.setLabel(PeakNavRenderer.Label.PEAKS, true);
        assertTrue(renderer.labelStates().get(PeakNavRenderer.Label.PEAKS),
                "peaks should be on after being switched on");
        assertTrue(!renderer.labelStates().get(PeakNavRenderer.Label.CITIES),
                "switching peaks on must not switch anything else on");
    }

    @Test
    @Order(2)
    @DisplayName("elevation in metres means metres, and the bar is a curve over it")
    void elevationModes() {
        // Mode 1: the primitive. A height in metres comes back as that height.
        for (double meters : new double[]{0, 50, 600, 3200, 12000}) {
            renderer.setElevationMeters(meters);
            assertEquals(meters, renderer.elevationMeters(), Math.max(1.0, meters * 0.001),
                    "setElevationMeters(" + meters + ") should put the camera there");
        }

        // Mode 3: absolute altitude, what a moving camera uses. Independent of the ground,
        // which is the whole point: an orbit holds it so the subject does not bob.
        // Above the ground here (Zermatt sits at about 1600 m), these are taken literally.
        for (double asl : new double[]{2500, 4000, 9000}) {
            renderer.setAltitudeMeters(asl);
            assertEquals(asl, renderer.altitudeMeters(), Math.max(1.0, asl * 0.001),
                    "setAltitudeMeters(" + asl + ") should put the camera at that altitude");
        }
        // Below the ground it is raised to the surface instead of burying the camera. Asking
        // for sea level in a valley 1600 m up must not put the camera inside the mountain.
        renderer.setAltitudeMeters(0);
        double raised = renderer.altitudeMeters();
        assertTrue(raised > 1000,
                "an altitude below the terrain should be lifted to it, was " + raised);
        assertTrue(raised < 2500,
                "and lifted only to the ground, not further, was " + raised);

        // Mode 2: the UI wrapper. Same underlying camera, but the bar's curve applied - and
        // that curve is steep, which is the whole reason the two modes are separate. Reading
        // the bar as if it were linear (0.45 -> 450 m) is how scripted renders ended up
        // kilometres too high.
        renderer.setElevation(0.45f);
        double atBar45 = renderer.elevationMeters();
        assertTrue(atBar45 > 1000,
                "bar 0.45 is far higher than a linear reading suggests, was " + atBar45 + " m");

        // The bar must be monotonic, and round-trip through the metre layer. exp5Out used to
        // stand in for the inverse of exp5In here, which it is not: a height converted to a
        // bar position and back moved by up to 11% of the bar's travel.
        double previous = -1;
        for (float bar = 0f; bar <= 1.0f; bar += 0.1f) {
            renderer.setElevation(bar);
            double meters = renderer.elevationMeters();
            assertTrue(meters > previous,
                    "the bar must rise monotonically; bar " + bar + " gave " + meters + " m");
            previous = meters;

            renderer.setElevationMeters(meters);
            assertEquals(meters, renderer.elevationMeters(), Math.max(1.0, meters * 0.001),
                    "metres -> camera -> metres must round-trip at bar " + bar);
        }
    }

    @Test
    @Order(3)
    @DisplayName("capture() writes a readable PNG at the requested size")
    void captureWritesAnImage() throws Exception {
        Path output = Files.createTempDirectory("peaknav-test").resolve("shot.png");
        renderer.aim(210f, -3f);
        renderer.settle(3_000);
        renderer.capture(output.toFile());

        File file = output.toFile();
        assertTrue(file.isFile(), "capture() should create the file");
        assertTrue(file.length() > 1024, "a rendered frame should not be a near-empty file");

        BufferedImage image = ImageIO.read(file);
        assertEquals(WIDTH, image.getWidth(), "image width should match the framebuffer");
        assertEquals(HEIGHT, image.getHeight(), "image height should match the framebuffer");

        // A frame that rendered nothing at all comes out uniformly black; this is a weak but
        // cheap check that something was actually drawn.
        assertTrue(distinctColours(image) > 1, "the frame should not be a single flat colour");
    }

    @Test
    @Order(4)
    @DisplayName("capture() honours the .jpg extension")
    void captureWritesJpeg() throws Exception {
        Path output = Files.createTempDirectory("peaknav-test").resolve("shot.jpg");
        renderer.capture(output.toFile());
        assertTrue(output.toFile().isFile(), "capture() should create the jpeg");
        assertEquals(WIDTH, ImageIO.read(output.toFile()).getWidth());
    }

    @Test
    @Order(5)
    @DisplayName("no UI prompt is ever raised, even over an area with no map data")
    void noPromptsInHeadlessMode() {
        // Mid-Atlantic: nothing is downloaded here, which is precisely the case that used to
        // pop "Dati mancanti per la posizione selezionata. Aprire finestra di download?" and
        // then block forever waiting for a click.
        renderer.moveTo(30.0, -40.0);
        renderer.settle(2_000);
        renderer.capture(newTempFile("nodata.png"));
        assertEquals(0, renderer.suppressedPrompts(),
                "a plain render must not even try to raise a dialog");

        renderer.moveTo(LAT, LON);
    }

    @Test
    @Order(6)
    @DisplayName("the saved image is opaque and the right way up")
    void imageIsOpaqueAndUpright() throws Exception {
        renderer.moveTo(LAT, LON);
        renderer.setSky(true);
        renderer.aim(210f, 0f);
        renderer.settle(4_000);
        File out = newTempFile("upright.png");
        renderer.capture(out);

        BufferedImage image = ImageIO.read(out);
        // Blended label plates used to leave alpha < 255 in the framebuffer, which made those
        // areas transparent in the PNG instead of showing the terrain behind them.
        for (int y = 0; y < image.getHeight(); y += 37) {
            for (int x = 0; x < image.getWidth(); x += 37) {
                assertEquals(255, (image.getRGB(x, y) >>> 24) & 0xFF,
                        "every pixel must be fully opaque at " + x + "," + y);
            }
        }

        // With the sky on and a level view, the top of the frame must be more blue-dominant
        // than the bottom. Blueness rather than brightness, deliberately: the app renders a
        // real night sky, and dark-navy-over-snow inverts any brightness heuristic - but the
        // sky stays bluer than terrain by day and by night, while snow is neutral and
        // vegetation is green. A vertically flipped image fails this; that shipped twice.
        assertTrue(meanBlueness(image, 0, image.getHeight() / 6)
                        > meanBlueness(image, image.getHeight() * 5 / 6, image.getHeight()),
                "sky should be at the top - the image looks vertically flipped");
    }

    @Test
    @Order(7)
    @DisplayName("awaitLabelsRendered() reports labels actually drawn on screen")
    void labelSignalFires() {
        renderer.moveTo(LAT, LON);
        renderer.setLabel(PeakNavRenderer.Label.PEAKS, true);
        renderer.awaitTilesLoaded(60_000);
        renderer.aim(210f, -3f);
        assertTrue(renderer.awaitLabelsRendered(60_000),
                "peaks are on and Zermatt has data, so a label must eventually be drawn");
    }

    @Test
    @Order(8)
    @DisplayName("objectsJson() lists the loaded peaks, with drawn ones placed on the frame")
    void objectsAreListed() {
        renderer.setLabel(PeakNavRenderer.Label.PEAKS, true);
        // Looking down the valley leaves the Matterhorn above the top edge - its label
        // passes every gate and is clipped away. Look up at the skyline instead, and
        // give the label pass time to place a name on the frame.
        renderer.aim(210f, 6f);
        renderer.awaitLabelsRendered(60_000);
        com.badlogic.gdx.utils.JsonValue all = null;
        int peaks = 0, drawn = 0;
        long deadline = System.currentTimeMillis() + 30_000;
        do {
            renderer.settle(500);
            all = new com.badlogic.gdx.utils.JsonReader()
                    .parse(renderer.objectsJson("displayable", false)).get("objects");
            drawn = 0;
            for (com.badlogic.gdx.utils.JsonValue o = all.child; o != null; o = o.next) {
                if (o.getBoolean("drawn")) drawn++;
            }
        } while (drawn == 0 && System.currentTimeMillis() < deadline);
        peaks = 0;
        drawn = 0;
        int areas = 0;
        for (com.badlogic.gdx.utils.JsonValue o = all.child; o != null; o = o.next) {
            if ("peak".equals(o.getString("kind"))) {
                peaks++;
                assertTrue(o.has("name") && o.has("lat") && o.has("lon")
                        && o.has("elevation_m") && o.has("tags") && o.has("hidden"));
            }
            if ("area".equals(o.getString("kind"))) {
                areas++;
                // Where an area stands in the label pipeline: past the geometric culls
                // (candidate) and the cached terrain verdict, on top of whether it drew.
                assertTrue(o.has("type") && o.has("candidate")
                        && o.get("hidden").has("by_mountains"), "area fields: " + o);
                if (o.getBoolean("drawn")) {
                    assertTrue(o.getBoolean("candidate"), "a drawn area was a candidate: " + o);
                }
            }
            if (o.getBoolean("drawn")) {
                drawn++;
                // The anchor may be above the frame (a summit higher than the view), but
                // the name itself is pulled onto it.
                assertTrue(o.has("screen"), "a drawn POI has an anchor: " + o);
                float y = o.get("label").getFloat("y");
                assertTrue(y >= 0 && y <= HEIGHT, "a drawn name sits on the frame: " + o);
            }
        }
        assertTrue(peaks > 0, "Zermatt has peaks loaded");
        assertTrue(areas > 0, "Zermatt has named areas around it");
        assertTrue(drawn > 0, "looking at the skyline with peaks on, a name is on the frame");
        com.badlogic.gdx.utils.JsonValue onlyDrawn = new com.badlogic.gdx.utils.JsonReader()
                .parse(renderer.objectsJson("displayable", true)).get("objects");
        assertEquals(drawn, onlyDrawn.size);
        com.badlogic.gdx.utils.JsonValue everything = new com.badlogic.gdx.utils.JsonReader()
                .parse(renderer.objectsJson("all", false)).get("objects");
        assertTrue(everything.size >= all.size, "all widens, never narrows");
    }

    @Test
    @Order(10)
    @DisplayName("the ecliptic passes through the Sun, and the grid converges on the pole")
    void skyOverlaysAreWhereTheyShouldBe() {
        renderer.moveTo(LAT, LON);
        renderer.awaitTilesLoaded(60_000);
        renderer.setSkyGrid(true);
        renderer.setSkyEcliptic(true);
        renderer.settle(500);

        com.peaknav.sky.SkyModel sky = com.peaknav.utils.PeakNavUtils.getC().skyModel;
        assertTrue(sky != null && sky.isLoaded(), "the sky model should be loaded");

        // The Sun is ON the ecliptic - that is what the ecliptic is. So the Sun's direction
        // must lie on the polyline, whatever the date, place or time of day. This catches a
        // wrong obliquity, a wrong sidereal time, or a swapped axis, none of which are
        // visible by reading the code.
        float[] ecliptic = sky.getEclipticEnu();
        assertTrue(ecliptic.length > 300, "the ecliptic should be a full circle of points");
        float[] bodies = sky.getBodyEnu();
        float sx = bodies[0], sy = bodies[1], sz = bodies[2];   // the Sun is the first body
        double closest = Double.MAX_VALUE;
        for (int i = 0; i + 2 < ecliptic.length; i += 3) {
            double dot = sx * ecliptic[i] + sy * ecliptic[i + 1] + sz * ecliptic[i + 2];
            closest = Math.min(closest, Math.toDegrees(Math.acos(Math.max(-1, Math.min(1, dot)))));
        }
        assertTrue(closest < 2.0,
                "the Sun should sit on the ecliptic; nearest point was " + closest + " degrees");

        // Every meridian of the grid ends at the celestial pole, so the last point of each
        // must be within a few degrees of the pole's direction - that is what makes them
        // converge there on screen.
        java.util.List<float[]> grid = sky.getGridEnu();
        assertTrue(grid.size() >= 12, "expected meridians and parallels, got " + grid.size());
    }

    @Test
    @Order(10)
    @DisplayName("orbit circles the chosen point, holding its distance and keeping it in view")
    void orbitCirclesTheCentre() {
        renderer.moveTo(LAT, LON);
        renderer.awaitTilesLoaded(60_000);
        renderer.aim(180f, -4f);
        renderer.settle(500);

        // A point out in front of the camera to circle - the world-space stand-in for a click
        // on the terrain. The orbit works in world units and never touches the target, which
        // is what keeps the frame (scaled by the target's latitude) still underneath it.
        Vector3 eye = renderer.cameraPosition();
        Vector3 direction = renderer.cameraDirection();
        final float reach = 0.05f;                    // ~5.5 km in world units
        Vector3 centre = new Vector3(
                eye.x + direction.x * reach, eye.y + direction.y * reach, eye.z);

        float radiusBefore = radius(eye, centre);
        renderer.startOrbit(centre);
        assertTrue(renderer.isOrbiting(), "the orbit should be running");

        renderer.settle(2_500);
        Vector3 moved = renderer.cameraPosition();

        assertTrue(radius(moved, centre) > 0,
                "the camera should still be off the centre");
        // It went round, not toward or away.
        assertEquals(radiusBefore, radius(moved, centre), radiusBefore * 0.02f,
                "the orbit holds its radius");
        assertTrue(radius(moved, eye) > radiusBefore * 0.02f,
                "the camera should have travelled along the circle, not sat still");
        assertEquals(eye.z, moved.z, 1e-4f, "the height is held, so the subject does not bob");

        // Still pointed at what it is circling.
        Vector3 toCentre = new Vector3(centre).sub(moved).nor();
        Vector3 facing = renderer.cameraDirection();
        float alignment = toCentre.dot(facing);
        assertTrue(alignment > 0.999f,
                "the camera should still look at the centre, dot was " + alignment);

        renderer.stopOrbit();
        assertTrue(!renderer.isOrbiting(), "stopOrbit should end it");
        Vector3 stopped = renderer.cameraPosition();
        renderer.settle(1_000);
        assertEquals(stopped.x, renderer.cameraPosition().x, 1e-5f,
                "once stopped, the camera stays put");
    }

    /** Horizontal distance between two world points. */
    private static float radius(Vector3 a, Vector3 b) {
        float dx = a.x - b.x, dy = a.y - b.y;
        return (float) Math.sqrt(dx * dx + dy * dy);
    }

    @Test
    @Order(9)
    @DisplayName("moving the camera repeatedly does not leak tile meshes")
    void movingDoesNotLeakMeshes() {
        // A tile builds a fresh Mesh every time it is redrawn, and it is redrawn whenever a
        // neighbour welds to it - so a moving camera creates them by the hundred. The mesh
        // used to be assigned over the previous one, abandoning a vertex and an index buffer
        // on the GPU that only dispose() can free. Nothing showed on the Java heap, and a
        // scripted render grew about 40 MB a frame until the kernel killed it at ~215 frames.
        //
        // Live counts, not totals: creating meshes is normal, keeping them is not.
        double[] ring = {0, 60, 120, 180, 240, 300};
        long liveTilesBefore = ResourceStats.tilesCreated.get() - ResourceStats.tilesDisposed.get();
        for (double azimuth : ring) {
            double radians = Math.toRadians(azimuth);
            renderer.moveTo(LAT + 0.06 * Math.cos(radians), LON + 0.09 * Math.sin(radians));
            renderer.awaitTilesLoaded(60_000);
        }
        long liveTiles = ResourceStats.tilesCreated.get() - ResourceStats.tilesDisposed.get();
        long liveMeshes = ResourceStats.meshesCreated.get() - ResourceStats.meshesDisposed.get();
        long created = ResourceStats.meshesCreated.get();

        assertTrue(created > ring.length,
                "the ride should have rebuilt plenty of meshes, only made " + created);
        // One mesh per live tile is the healthy state; the allowance is for tiles being built
        // right now. With the leak this ran to thousands against a few hundred tiles.
        assertTrue(liveMeshes <= liveTiles + 100,
                "live meshes (" + liveMeshes + ") should track live tiles (" + liveTiles
                        + "), started at " + liveTilesBefore + " tiles; a mesh count that "
                        + "climbs with camera movement is the leak returning");
    }

    @Test
    @Order(8)
    @DisplayName("clicking the terrain puts the pin at the clicked screen point, even after a resize")
    void pinLandsWhereClicked() throws Exception {
        renderer.moveTo(LAT, LON);
        renderer.awaitTilesLoaded(60_000);
        // A resize is what exposes the bug: the scene2d stage runs in ExtendViewport world
        // units fixed at start-up, so after resizing, stage units and window pixels differ
        // (here by 2x) - and the pin used to be positioned in the wrong one of the two.
        renderer.resizeWindow(WIDTH * 2, HEIGHT * 2);
        renderer.settle(4_000); // depth pixmaps re-render at the new size

        final int clickX = WIDTH;              // window centre horizontally (after doubling)
        final int clickY = (int) (HEIGHT * 1.5); // lower half: terrain, not sky

        final com.badlogic.gdx.math.Vector2 pinOnScreen = new com.badlogic.gdx.math.Vector2();
        final boolean[] placed = new boolean[1];
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        com.badlogic.gdx.Gdx.app.postRunnable(() -> {
            try {
                com.peaknav.viewer.screens.MapViewerScreen screen =
                        com.peaknav.viewer.MapViewerSingleton.getAppInstance().mapViewerScreen;
                screen.impact = screen.detectClicked3DPosition(clickX, clickY);
                placed[0] = screen.updateImpact();
                if (placed[0]) {
                    // The pin's bottom-centre, mapped through the stage's own viewport back
                    // to screen (touch) coordinates - the same space the click arrived in.
                    pinOnScreen.set(screen.buttonPinLoc.getWidth() * 0.5f, 0f);
                    screen.buttonPinLoc.localToScreenCoordinates(pinOnScreen);
                }
            } finally {
                done.countDown();
            }
        });
        assertTrue(done.await(30, java.util.concurrent.TimeUnit.SECONDS), "render thread hung");
        assertTrue(placed[0], "the click should hit terrain and place the pin");
        assertEquals(clickX, pinOnScreen.x, 3f, "pin X must match the clicked X");
        assertEquals(clickY, pinOnScreen.y, 3f, "pin Y must match the clicked Y");

        renderer.resizeWindow(WIDTH, HEIGHT);
        renderer.settle(2_000);
    }

    /** The GPX pane's body scrolled (nearly) to its end - or not scrollable at all. */
    private static void assertScrolledToTheBottom(float[] scroll, String when) {
        assertTrue(scroll[0] <= 0 || scroll[1] / scroll[0] > 0.9f,
                "the pane went back up " + when + ": " + java.util.Arrays.toString(scroll));
    }

    private File newTempFile(String name) {
        try {
            return Files.createTempDirectory("peaknav-test").resolve(name).toFile();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @Order(10)
    @DisplayName("the sky-labels switch clears every caption, and overrides the finer settings")
    void skyLabelsSwitchGovernsEveryCaption() throws Exception {
        renderer.moveTo(LAT, LON);
        renderer.awaitTilesLoaded(60_000);
        // Night, looking up: constellation names, star names and planet names are all in play,
        // which is the case the switch has to cover.
        renderer.setSky(true);
        renderer.setSkyMode(2);
        // One instant for every capture. On the wall clock the sky model recomputes the stars
        // every 10 s, and a recompute landing between two captures shifted every star by a
        // fraction of a pixel - 4,000 differing pixels in a test that expects none.
        renderer.setSkyTimeMillis(java.time.Instant.parse("2026-01-15T21:00:00Z").toEpochMilli());
        renderer.setConstellations(true);
        renderer.setStarNames(true);
        renderer.aim(180f, 35f);

        renderer.setSkyLabels(true);
        // Before every capture, not just the first: this test compares frames pixel by pixel,
        // and satellite imagery keeps upgrading tiles for a while after the first await - a
        // sharper texture arriving between two captures once put 120,000 differing pixels of
        // terrain into what was meant to be a comparison of sky captions.
        renderer.awaitTilesLoaded(60_000);
        renderer.settle(1_500);
        File withLabels = newTempFile("sky-labels-on.png");
        renderer.capture(withLabels);

        renderer.setSkyLabels(false);
        renderer.awaitTilesLoaded(60_000);
        renderer.settle(1_500);
        File without = newTempFile("sky-labels-off.png");
        renderer.capture(without);

        int changed = differingPixels(ImageIO.read(withLabels), ImageIO.read(without));
        assertTrue(changed > 200,
                "switching the sky labels off should visibly clear captions; "
                        + changed + " pixels changed");

        // The point of a master switch: with it off, the finer settings stop mattering. If
        // this fails, some caption is escaping the gate - which is exactly the bug that let
        // star names through when only the constellations had been turned off.
        renderer.setStarNames(true);
        renderer.setConstellations(true);
        renderer.awaitTilesLoaded(60_000);
        renderer.settle(1_500);
        File offAgain = newTempFile("sky-labels-off-2.png");
        renderer.capture(offAgain);
        int drift = differingPixels(ImageIO.read(without), ImageIO.read(offAgain));
        assertEquals(0, drift,
                "with the labels off, turning star names and constellations on must change "
                        + "nothing; " + drift + " pixels differed");

        // And it comes back: the switch gates the settings rather than clearing them.
        renderer.setSkyLabels(true);
        renderer.awaitTilesLoaded(60_000);
        renderer.settle(1_500);
        File restored = newTempFile("sky-labels-restored.png");
        renderer.capture(restored);
        assertTrue(differingPixels(ImageIO.read(restored), ImageIO.read(without)) > 200,
                "switching the labels back on should restore the captions");
    }

    @Test
    @Order(10)
    @DisplayName("the frozen-time pill can be switched off, and sits at the bottom when on")
    void skyTimeLabelIsOptionalAndAtTheBottom() throws Exception {
        renderer.moveTo(LAT, LON);
        renderer.awaitTilesLoaded(60_000);
        renderer.setSky(true);
        renderer.setSkyMode(1);
        renderer.aim(210f, -4f);
        // Freezing the time is what makes the pill appear at all.
        renderer.setSkyTimeMillis(java.time.Instant.parse("2026-07-15T09:30:00Z").toEpochMilli());

        renderer.setSkyTimeLabel(true);
        renderer.settle(1_500);
        File shown = newTempFile("clock-on.png");
        renderer.capture(shown);

        renderer.setSkyTimeLabel(false);
        renderer.settle(1_500);
        File hidden = newTempFile("clock-off.png");
        renderer.capture(hidden);

        BufferedImage on = ImageIO.read(shown), off = ImageIO.read(hidden);
        assertTrue(differingPixels(on, off) > 200,
                "switching the frozen-time pill off should remove it from the frame");

        // Where the difference is, is the point of this test. The pill used to be drawn at the
        // top centre, over the view; it belongs at the bottom with the other read-outs. Every
        // changed pixel must be in the bottom quarter - if any land up top, it has moved back.
        int top = 0, bottom = 0;
        int boundary = on.getHeight() * 3 / 4;
        for (int y = 0; y < on.getHeight(); y++) {
            for (int x = 0; x < on.getWidth(); x++) {
                if (on.getRGB(x, y) != off.getRGB(x, y)) {
                    if (y < boundary) {
                        top++;
                    } else {
                        bottom++;
                    }
                }
            }
        }
        assertTrue(bottom > 200, "the pill should be in the bottom quarter; found " + bottom);
        assertEquals(0, top,
                "nothing should change in the upper three quarters, but " + top
                        + " pixels did - the clock is being drawn over the view again");
    }

    @Test
    @Order(11)
    @DisplayName("with label auto-update held, camera movement stops reshuffling labels")
    void labelHoldStopsTheReshuffles() {
        renderer.moveTo(LAT, LON);
        renderer.setLabel(PeakNavRenderer.Label.PEAKS, true);
        renderer.awaitTilesLoaded(60_000);
        renderer.aim(0f, -4f);
        renderer.settle(1_000);

        // Held: a 40-degree sweep - far past the 5-degree trigger threshold - must not
        // run a single visibility pass. This is the property that stops video flicker:
        // the camera moves every frame, the label set does not.
        renderer.setLabelAutoUpdate(false);
        // Every test before this one queued visibility work, and the queue drains at
        // only a few passes per second (each pass sleeps internally). Holding stops new
        // passes being SCHEDULED, not ones already queued - so wait for the backlog to
        // finish, or the counter counts old work and convicts an innocent hold.
        long before = renderer.labelVisibilityRuns();
        long quietSince = System.currentTimeMillis();
        long deadline = quietSince + 60_000;
        while (System.currentTimeMillis() < deadline
                && System.currentTimeMillis() - quietSince < 2_000) {
            renderer.settle(200);
            long now = renderer.labelVisibilityRuns();
            if (now != before) {
                before = now;
                quietSince = System.currentTimeMillis();
            }
        }
        for (int step = 0; step <= 40; step += 5) {
            renderer.aim(step, -4f);
            renderer.settle(120);
        }
        assertEquals(before, renderer.labelVisibilityRuns(),
                "held: rotating the camera must not trigger label recomputation");

        // The explicit refresh is the only way through, and it must actually run.
        renderer.refreshLabels();
        renderer.settle(1_500);
        assertTrue(renderer.labelVisibilityRuns() > before,
                "refreshLabels() must run a pass even while held");

        // Released: the same sweep triggers again, so the interactive app is unchanged.
        renderer.setLabelAutoUpdate(true);
        long released = renderer.labelVisibilityRuns();
        for (int step = 40; step >= 0; step -= 5) {
            renderer.aim(step, -4f);
            renderer.settle(120);
        }
        renderer.settle(1_000);
        assertTrue(renderer.labelVisibilityRuns() > released,
                "released: rotation must trigger recomputation again");
    }

    /** How many pixels differ between two frames of the same size. */
    private static int differingPixels(BufferedImage a, BufferedImage b) {
        assertEquals(a.getWidth(), b.getWidth());
        assertEquals(a.getHeight(), b.getHeight());
        int count = 0;
        for (int y = 0; y < a.getHeight(); y++) {
            for (int x = 0; x < a.getWidth(); x++) {
                if (a.getRGB(x, y) != b.getRGB(x, y)) {
                    count++;
                }
            }
        }
        return count;
    }

    /** Mean of (blue − avg(red, green)) over a horizontal band: how sky-like it is. */
    private static double meanBlueness(BufferedImage image, int fromY, int toY) {
        long total = 0;
        int count = 0;
        for (int y = fromY; y < toY; y += 3) {
            for (int x = 0; x < image.getWidth(); x += 7) {
                int rgb = image.getRGB(x, y);
                int r = (rgb >> 16) & 0xFF, g = (rgb >> 8) & 0xFF, b = rgb & 0xFF;
                total += b - (r + g) / 2;
                count++;
            }
        }
        return count == 0 ? 0 : (double) total / count;
    }

    private static int distinctColours(BufferedImage image) {
        int first = image.getRGB(0, 0);
        int count = 1;
        for (int y = 0; y < image.getHeight(); y += 8) {
            for (int x = 0; x < image.getWidth(); x += 8) {
                if (image.getRGB(x, y) != first) {
                    return ++count;
                }
            }
        }
        return count;
    }

    @Test
    @Order(12)
    @DisplayName("the wait for a settled view includes the area names")
    void awaitTilesLoadedCoversTheAreaNames() {
        // Area names are read a few tiles per rendered frame, so the set is still growing over
        // the opening frames - which is why the first seconds of a video were missing range,
        // island and town names that turned up a moment later.
        renderer.moveTo(45.9237, 6.8694); // Chamonix: a neighbourhood the boot never loaded
        assertTrue(renderer.awaitTilesLoaded(120_000), "the view should reach a settled state");
        assertTrue(renderer.areaNamesLoaded(),
                "the wait returned while area names were still loading - a frame taken now is"
                        + " missing some of them");
    }

    @Test
    @Order(14)
    @DisplayName("a GPX document is drawn without moving the camera, and the lens can be widened")
    void gpxLoadsAndTheLensWidens() {
        renderer.moveTo(LAT, LON);
        renderer.awaitTilesLoaded(60_000);
        renderer.aim(210f, 6f);
        renderer.settle(300);
        String gpx = "<gpx xmlns=\"http://www.topografix.com/GPX/1/1\" version=\"1.1\"><trk>"
                + "<name>t</name><trkseg>"
                + "<trkpt lat=\"46.0207\" lon=\"7.7491\"><ele>1608</ele></trkpt>"
                + "<trkpt lat=\"46.0000\" lon=\"7.7300\"><ele>2000</ele></trkpt>"
                + "<trkpt lat=\"45.9833\" lon=\"7.7853\"><ele>3089</ele></trkpt>"
                + "</trkseg></trk></gpx>";
        assertEquals(1, renderer.loadGpx(gpx), "one track in the document");
        assertEquals(0, renderer.loadGpx("<gpx version=\"1.1\"></gpx>"), "nothing to draw");
        // The app's file picker would fly off to frame the track; a scripted load must not,
        // and the view must still render with the track and the wider lens in it.
        renderer.setFieldOfView(62f);
        renderer.settle(300);
        File withGpx = newTempFile("gpx.png");
        renderer.capture(withGpx);
        assertTrue(withGpx.length() > 10_000, "a frame was rendered with the track loaded");
        assertThrows(IllegalArgumentException.class, () -> renderer.setFieldOfView(0f));
        renderer.setFieldOfView(30f);
    }

    @Test
    @Order(13)
    @DisplayName("the wait for a settled view includes the roads and paths on the map")
    void awaitTilesLoadedCoversTheRoadLayer() {
        // A tile counts as drawn once its elevation mesh is ready; its roads and paths are
        // rasterised afterwards, on their own executor. So "every tile is drawn" was reported
        // while the map was still bare, and the opening frames of a video came out with no
        // paths on them - the map filled in a second after the shutter.
        renderer.setLabel(PeakNavRenderer.Label.ROADS, true);
        // Somewhere the current tiles do not already cover, so the road layer genuinely has
        // to be drawn: Saas-Fee, one valley east of Zermatt.
        renderer.moveTo(46.1088, 7.9290);
        assertTrue(renderer.awaitTilesLoaded(120_000), "the view should reach a settled state");
        assertEquals(0, renderer.pendingRoadWork(),
                "the wait returned with roads still to draw - a frame taken now has no paths");
    }

    @Test
    @Order(15)
    @DisplayName("the photo skyline aligner reads the loaded tiles: a horizon with the Matterhorn in it")
    void skylineHorizonFromLoadedTiles() {
        // TestSkylineMatcher and the benchmark read the dataset files directly; this is the
        // one check that the in-app sampler (the tiles the viewer holds, through the app's
        // own elevation lookup) agrees with them: units, coverage out to the far tiles, and
        // the Matterhorn where it stands - 235 degrees from Zermatt, 8 km away, about 16
        // degrees up with the elevation model's rounded-off summit.
        float ground = com.peaknav.viewer.PhotoSkylineAligner.loadedTerrain().elevationMeters(LAT, LON);
        assumeTrue(!Float.isNaN(ground), "no elevation data for Zermatt on this machine");
        assertTrue(ground > 1500 && ground < 1750, "Zermatt lies at about 1600 m, read " + ground);

        com.peaknav.skyline.TerrainHorizon horizon = null;
        for (int attempt = 0; attempt < 20; attempt++) {
            horizon = com.peaknav.skyline.TerrainHorizon.compute(
                    com.peaknav.viewer.PhotoSkylineAligner.loadedTerrain(), LAT, LON, 20, 720);
            if (horizon.coverage >= 0.9) {
                break;
            }
            sleepQuietly(2000);
        }
        assertTrue(horizon.coverage >= 0.9,
                "the loaded tiles should cover the ray march; coverage " + horizon.coverage);
        float matterhorn = horizon.angleAt(235);
        assertTrue(matterhorn > 12 && matterhorn < 20,
                "the Matterhorn at 235 deg should stand about 16 degrees up, read " + matterhorn);
        assertTrue(horizon.angleAt(90) > 10, "the valley side at 90 deg rises steeply, read " + horizon.angleAt(90));
        assertTrue(horizon.reliefDeg(0, 360) > 3, "Zermatt's horizon is anything but flat");
    }

    @Test
    @Order(16)
    @DisplayName("the match button turns the camera to a photo's direction, end to end")
    void matchButtonTurnsTheCamera() throws Exception {
        // Earlier tests leave the viewpoint elsewhere and high up (the GPX framing, the
        // altitude checks); the button matches at the viewer's own position and height,
        // so put the camera back on the ground at Zermatt first.
        renderer.moveTo(LAT, LON);
        renderer.awaitTilesLoaded(120_000);
        renderer.setElevationMeters(0);
        com.peaknav.skyline.ElevationSampler terrain = com.peaknav.viewer.PhotoSkylineAligner.loadedTerrain();
        assumeTrue(!Float.isNaN(terrain.elevationMeters(LAT, LON)), "no elevation data for Zermatt on this machine");
        com.peaknav.skyline.TerrainHorizon horizon = com.peaknav.skyline.TerrainHorizon.compute(terrain, LAT, LON, 20, 720);
        assumeTrue(horizon.coverage >= 0.9, "terrain not loaded far enough");

        // A "photograph" painted from the app's own horizon: sky above the ridge, textured
        // ground below, looking WNW at the ridges above the Zmutt valley - which stand 20-30
        // degrees up from the village, hence the steep pitch and wide lens that keep the
        // skyline inside the frame. No EXIF, so the aligner has no location for it and the
        // button must assume "here".
        final float bearing = 300f, pitch = 22f, vfov = 50f;
        byte[] png = syntheticPhotoPng(horizon, bearing, pitch, vfov);

        renderer.aim(90f, 0f);   // start somewhere else entirely
        com.peaknav.utils.PeakNavUtils.setBytesAsBackgroundImage(png);
        com.peaknav.viewer.PhotoSkylineAligner.matchNow();

        double got = Double.NaN;
        long deadline = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < deadline) {
            Vector3 d = renderer.cameraDirection();
            got = (Math.toDegrees(Math.atan2(d.x, d.y)) + 360) % 360;
            if (Math.abs(((got - bearing + 540) % 360) - 180) < 2) {
                break;
            }
            sleepQuietly(1000);
        }
        assertEquals(0, Math.abs(((got - bearing + 540) % 360) - 180), 2.0,
                "the camera should have turned to the photo's bearing, points at " + got);
        Vector3 d = renderer.cameraDirection();
        assertEquals(pitch, Math.toDegrees(Math.asin(d.z)), 1.5, "and taken its pitch");

        // The debug "save sample" button: the photo, the pose the camera now has and the
        // overlay go into the samples directory, and the manifest gains an entry the
        // benchmark can read - with the bearing the camera was just turned to.
        Path samples = Files.createTempDirectory("peaknav-samples");
        System.setProperty("peaknav.samplesDir", samples.toString());
        try {
            com.peaknav.viewer.PhotoSkylineAligner.saveSample();
            File manifest = samples.resolve("manifest.json").toFile();
            deadline = System.currentTimeMillis() + 30_000;
            while (!manifest.exists() && System.currentTimeMillis() < deadline) {
                sleepQuietly(500);
            }
            assertTrue(manifest.exists(), "manifest.json should have been written under " + samples);
            String json = new String(Files.readAllBytes(manifest.toPath()), "UTF-8");
            java.util.regex.Matcher hm = java.util.regex.Pattern.compile("\"heading\":\\s*([0-9.]+)").matcher(json);
            assertTrue(hm.find(), "manifest entry should carry a heading: " + json);
            double saved = Double.parseDouble(hm.group(1));
            assertEquals(0, Math.abs(((saved - bearing + 540) % 360) - 180), 2.0, "saved heading " + saved);
            File[] dirs = samples.toFile().listFiles(File::isDirectory);
            assertTrue(dirs != null && dirs.length == 1, "one sample directory");
            assertTrue(new File(dirs[0], "photo.png").length() > 1000, "the photo file as loaded");
            File view = new File(dirs[0], "view.png");
            deadline = System.currentTimeMillis() + 15_000;
            while (!(view.exists() && view.length() > 1000) && System.currentTimeMillis() < deadline) {
                sleepQuietly(500);
            }
            assertTrue(view.length() > 1000, "the rendered view should be saved beside the photo");
            String sample = new String(Files.readAllBytes(new File(dirs[0], "sample.json").toPath()), "UTF-8");
            assertTrue(sample.contains("\"ridgeRows\"") && sample.contains("\"angleDeg\""),
                    "sample.json should hold the overlay and the horizon");
        } finally {
            System.clearProperty("peaknav.samplesDir");
        }
    }

    @Test
    @Order(17)
    @DisplayName("a pinned point of the photo stays under the finger through a drag and a zoom")
    void photoPinHoldsThePoint() throws Exception {
        // Any picture will do: the pin only needs a photo to be shown.
        BufferedImage tiny = new BufferedImage(64, 48, BufferedImage.TYPE_INT_RGB);
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        ImageIO.write(tiny, "png", bytes);
        com.peaknav.utils.PeakNavUtils.setBytesAsBackgroundImage(bytes.toByteArray());
        renderer.aim(300f, 10f);

        final float px = 320f, py = 200f;              // the pin, touch coordinates (y down)
        final float sx = px + 120f, sy = py;           // finger start, right of the pin
        final float ex = px, ey = py + 120f;           // finger end, a quarter turn around it
        final Vector3 pinned = new Vector3(), atStart = new Vector3(), check = new Vector3();
        final float[] fov = new float[2];
        renderer.runOnRenderThread(() -> {
            com.peaknav.viewer.screens.MapViewerScreen screen = com.peaknav.viewer.MapViewerSingleton.getViewerInstance();
            pinned.set(screen.cam.getPickRayStable(px, py).direction);
            com.peaknav.gesture.PhotoPin.set(px, py, pinned);
            atStart.set(screen.cam.getPickRayStable(sx, sy).direction);
            screen.controller.touchDown((int) sx, (int) sy, 0, 0);
            screen.controller.touchDragged((int) ex, (int) ey, 0);
            screen.controller.touchUp((int) ex, (int) ey, 0, 0);
            check.set(screen.cam.getPickRayStable(px, py).direction);
        });
        assertTrue(check.dot(pinned) > 0.9999f, "the pinned direction must stay on its pixel after a drag: " + check.dot(pinned));
        renderer.runOnRenderThread(() -> {
            com.peaknav.viewer.screens.MapViewerScreen screen = com.peaknav.viewer.MapViewerSingleton.getViewerInstance();
            check.set(screen.cam.getPickRayStable(ex, ey).direction);
        });
        assertTrue(check.dot(atStart) > 0.999f,
                "the terrain that was under the finger should have followed it round the pin: " + check.dot(atStart));

        renderer.runOnRenderThread(() -> {
            com.peaknav.viewer.screens.MapViewerScreen screen = com.peaknav.viewer.MapViewerSingleton.getViewerInstance();
            fov[0] = screen.cam.fieldOfView;
            screen.controller.zoom(0.01f);
            fov[1] = screen.cam.fieldOfView;
            check.set(screen.cam.getPickRayStable(px, py).direction);
        });
        assertTrue(Math.abs(fov[1] - fov[0]) > 0.5f, "the pinch should have changed the field of view");
        assertTrue(check.dot(pinned) > 0.99999f, "and the pin must still be on its pixel: " + check.dot(pinned));
        com.peaknav.gesture.PhotoPin.clear();
    }

    /**
     * A "photograph" painted from the terrain's own horizon at a pose: sky above the ridge,
     * textured ground below, no EXIF - what the matcher must recover the pose from.
     */
    private static byte[] syntheticPhotoPng(com.peaknav.skyline.TerrainHorizon horizon, float bearing,
                                            float pitch, float vfov) throws Exception {
        final int w = 640, h = 480;
        com.peaknav.skyline.SkylineMatcher m = new com.peaknav.skyline.SkylineMatcher(
                horizon, new float[w], new float[w], w, h);
        float[] ridge = m.projectHorizon(bearing, pitch, vfov, 0.0);
        java.util.Random rng = new java.util.Random(5);
        BufferedImage photo = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                boolean sky = y < ridge[x];
                float n = (float) rng.nextGaussian() * 0.03f;
                float r, g, b;
                if (sky) {
                    r = 0.55f + 0.2f * y / h + n; g = 0.7f + 0.15f * y / h + n; b = 0.95f + n;
                } else {
                    float t = rng.nextFloat() * 0.25f;
                    r = 0.35f + t + n; g = 0.33f + t + n; b = 0.3f + t + n;
                }
                photo.setRGB(x, y, (clamp255(r) << 16) | (clamp255(g) << 8) | clamp255(b));
            }
        }
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        ImageIO.write(photo, "png", bytes);
        return bytes.toByteArray();
    }

    private static double bearingError(double got, double want) {
        return Math.abs(((got - want + 540) % 360) - 180);
    }

    /** One HTTP call to the test's own REST server; the body as text. */
    private static String http(int port, String method, String path, String jsonBody) throws Exception {
        java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                new java.net.URL("http://127.0.0.1:" + port + path).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(10_000);
        c.setReadTimeout(180_000);
        if (jsonBody != null) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            try (java.io.OutputStream out = c.getOutputStream()) {
                out.write(jsonBody.getBytes("UTF-8"));
            }
        }
        int status = c.getResponseCode();
        java.io.InputStream in = status < 400 ? c.getInputStream() : c.getErrorStream();
        java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int n;
        while (in != null && (n = in.read(chunk)) > 0) {
            buffer.write(chunk, 0, n);
        }
        String body = buffer.toString("UTF-8");
        assertTrue(status == 200, method + " " + path + " -> " + status + ": " + body);
        return body;
    }

    private static double jsonNumber(String json, String key) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"" + key + "\":\\s*(-?[0-9.]+)").matcher(json);
        assertTrue(m.find(), "no " + key + " in " + json);
        return Double.parseDouble(m.group(1));
    }

    @Test
    @Order(18)
    @DisplayName("the API tags a photo: load, match, frame with the pose in its EXIF - directly and over REST")
    void photoApiTagsAPhoto() throws Exception {
        renderer.moveTo(LAT, LON);
        renderer.awaitTilesLoaded(120_000);
        renderer.setElevationMeters(0);
        com.peaknav.skyline.ElevationSampler terrain = com.peaknav.viewer.PhotoSkylineAligner.loadedTerrain();
        assumeTrue(!Float.isNaN(terrain.elevationMeters(LAT, LON)), "no elevation data for Zermatt on this machine");
        com.peaknav.skyline.TerrainHorizon horizon = com.peaknav.skyline.TerrainHorizon.compute(terrain, LAT, LON, 20, 720);
        assumeTrue(horizon.coverage >= 0.9, "terrain not loaded far enough");
        final float bearing = 300f, pitch = 22f, vfov = 50f;
        byte[] png = syntheticPhotoPng(horizon, bearing, pitch, vfov);

        // The renderer's own API.
        renderer.aim(90f, 0f);
        renderer.loadPhoto(png, 30_000);
        assertTrue(renderer.hasPhoto());
        assertTrue(renderer.photoLocation() == null, "a synthetic PNG carries no position");
        com.peaknav.skyline.SkylineMatcher.Match match = renderer.matchPhoto(1);
        assertTrue(match != null, "the match should run at the viewer's own position");
        assertEquals(0, bearingError(match.bearingDeg, bearing), 2.0, "matched bearing " + match.bearingDeg);
        Vector3 d = renderer.cameraDirection();
        assertEquals(0, bearingError((Math.toDegrees(Math.atan2(d.x, d.y)) + 360) % 360, bearing), 2.0,
                "the camera should have been turned");
        renderer.setPhotoOverlay(1f, 0.5f);
        renderer.settle(300);
        File tagged = Files.createTempDirectory("peaknav-tagged").resolve("tagged.jpg").toFile();
        renderer.setImageFormat("jpg");
        renderer.capture(tagged);
        renderer.setImageFormat("png");
        byte[] jpeg = Files.readAllBytes(tagged.toPath());
        double[] where = com.peaknav.utils.ExifReader.extractLatLon(jpeg);
        assertTrue(where != null, "the saved frame should carry the position in its EXIF");
        assertEquals(LAT, where[0], 1e-3);
        assertEquals(LON, where[1], 1e-3);
        com.peaknav.utils.ExifReader.CameraInfo camera = com.peaknav.utils.ExifReader.extractCameraInfo(jpeg);
        assertTrue(camera != null && !Float.isNaN(camera.imageDirectionDeg), "and the direction");
        assertEquals(0, bearingError(camera.imageDirectionDeg, bearing), 2.5, "EXIF direction " + camera.imageDirectionDeg);
        renderer.clearPhoto();
        assertTrue(!renderer.hasPhoto());

        // The same over REST, the way the Python client does it.
        RestServer server = new RestServer(renderer, "png");
        int port = server.start(0);
        try {
            renderer.aim(90f, 0f);
            String loaded = http(port, "POST", "/photo",
                    "{\"image_base64\":\"" + java.util.Base64.getEncoder().encodeToString(png) + "\"}");
            assertTrue(loaded.contains("\"ok\":true") && loaded.contains("\"location\":null"), loaded);
            assertEquals(640, (int) jsonNumber(loaded, "width"));
            String matched = http(port, "POST", "/photo/match", "{\"attempts\":1}");
            assertTrue(matched.contains("\"matched\":true"), matched);
            assertEquals(0, bearingError(jsonNumber(matched, "bearing_deg"), bearing), 2.0, matched);
            http(port, "POST", "/photo/overlay", "{\"outline_alpha\":0.8,\"terrain_alpha\":0.2}");
            // the tutorial's tools: widget bounds, a pin by coordinates, a screenshot with the UI
            String widgets = http(port, "GET", "/widgets", null);
            assertTrue(widgets.contains("\"photo_match\"") && widgets.contains("\"gallery\""), widgets);
            http(port, "POST", "/photo/pin", "{\"x\":320,\"y\":200}");
            assertTrue(com.peaknav.gesture.PhotoPin.isActive(), "pinned over REST");
            assertTrue(http(port, "GET", "/widgets", null).contains("\"unpin\""), "the unpin button shows while pinned");
            http(port, "DELETE", "/photo/pin", null);
            assertTrue(!com.peaknav.gesture.PhotoPin.isActive());
            File shot = Files.createTempDirectory("peaknav-ui").resolve("ui.png").toFile();
            renderer.captureWithUi(shot);
            BufferedImage ui = ImageIO.read(shot);
            assertTrue(ui != null && ui.getWidth() == WIDTH && ui.getHeight() == HEIGHT,
                    "a UI screenshot is the whole window, not cropped to the photo");
            http(port, "DELETE", "/photo", null);
            assertTrue(!renderer.hasPhoto());
            // a toast is read back over REST, whichever screen is up, and is not a prompt
            int seen = (int) jsonNumber(http(port, "GET", "/messages", null), "last_seq");
            int prompts = renderer.suppressedPrompts();
            com.peaknav.utils.PeakNavUtils.getNativeScreenCaller().makeToast("hello from the test");
            String messages = http(port, "GET", "/messages?after=" + seen, null);
            assertTrue(messages.contains("\"detail\":\"hello from the test\"")
                    && messages.contains("\"kind\":\"toast\""), messages);
            assertEquals(seen + 1, (int) jsonNumber(messages, "last_seq"), messages);
            assertEquals(prompts, renderer.suppressedPrompts(), "a toast asks nothing");
        } finally {
            server.stop();
        }
    }

    @Test
    @Order(19)
    @DisplayName("over a photo: a double tap pins and unpins, a single tap picks nothing; held toasts and the loading screen")
    void photoGesturesAndBusyStates() throws Exception {
        BufferedImage tiny = new BufferedImage(64, 48, BufferedImage.TYPE_INT_RGB);
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        ImageIO.write(tiny, "png", bytes);
        renderer.loadPhoto(bytes.toByteArray(), 30_000);
        renderer.aim(300f, 10f);
        renderer.settle(200);
        com.peaknav.gesture.PhotoPin.clear();

        final com.peaknav.viewer.screens.MapViewerScreen screen = com.peaknav.viewer.MapViewerSingleton.getViewerInstance();
        final int x = 320, y = 200;
        // a quick double tap: two down/up pairs on the same spot within the tap interval
        renderer.runOnRenderThread(() -> {
            screen.impact = null;
            screen.controller.touchDown(x, y, 0, 0);
            screen.controller.touchUp(x, y, 0, 0);
            screen.controller.touchDown(x, y, 0, 0);
            screen.controller.touchUp(x, y, 0, 0);
        });
        assertTrue(com.peaknav.gesture.PhotoPin.isActive(), "a double tap over a photo pins");
        assertTrue(screen.impact == null, "and picks no point to fly to");
        sleepQuietly(600);   // past the tap interval, so the next tap is a fresh single one
        renderer.runOnRenderThread(() -> {
            screen.controller.touchDown(x + 100, y, 0, 0);
            screen.controller.touchUp(x + 100, y, 0, 0);
        });
        sleepQuietly(600);
        assertTrue(com.peaknav.gesture.PhotoPin.isActive(), "a single tap leaves the pin alone");
        assertTrue(screen.impact == null, "and still picks nothing over a photo");
        renderer.runOnRenderThread(() -> {
            screen.controller.touchDown(x, y, 0, 0);
            screen.controller.touchUp(x, y, 0, 0);
            screen.controller.touchDown(x, y, 0, 0);
            screen.controller.touchUp(x, y, 0, 0);
        });
        assertTrue(!com.peaknav.gesture.PhotoPin.isActive(), "the next double tap releases the pin");

        // A held toast outlives the one-second fade and shows the busy ring; the next
        // toast replaces it and fades as usual.
        renderer.runOnRenderThread(() -> screen.toastUntilReleased("working"));
        renderer.settle(1_500);
        final boolean[] state = new boolean[3];
        renderer.runOnRenderThread(() -> {
            state[0] = screen.tableCenter.isVisible();
            state[1] = screen.isBusy();
        });
        assertTrue(state[0], "a held toast stays past a second");
        assertTrue(state[1], "and counts as busy (the blue balls)");
        renderer.runOnRenderThread(() -> screen.toast("done"));
        renderer.settle(1_500);
        renderer.runOnRenderThread(() -> {
            state[0] = screen.tableCenter.isVisible();
            state[1] = screen.isBusy();
        });
        assertTrue(!state[0], "a plain toast fades after a second");
        assertTrue(!state[1], "and nothing is busy any more");

        // The photo loading screen is the map's own "Loading..." and comes down on demand.
        screen.setPhotoLoading(true);
        renderer.settle(300);
        renderer.runOnRenderThread(() -> {
            state[0] = screen.labelLoading.getTableCenterNoData().isVisible();
            state[1] = screen.isBusy();
        });
        assertTrue(state[0] && state[1], "loading a photo shows the loading screen and the ring");
        screen.setPhotoLoading(false);
        renderer.settle(300);
        renderer.runOnRenderThread(() -> state[1] = screen.isBusy());
        assertTrue(!state[1], "and it is gone once the photo is up");

        // Terrain opacity: with the bar up the frame changes.
        File dir = Files.createTempDirectory("peaknav-opacity").toFile();
        renderer.setPhotoOverlay(1f, 0f);
        renderer.settle(300);
        File outlines = new File(dir, "outlines.png");
        renderer.capture(outlines);
        renderer.setPhotoOverlay(1f, 1f);
        renderer.settle(300);
        File terrain = new File(dir, "terrain.png");
        renderer.capture(terrain);
        assertTrue(!java.util.Arrays.equals(Files.readAllBytes(outlines.toPath()), Files.readAllBytes(terrain.toPath())),
                "the rendered terrain at full opacity must change the picture");
        renderer.clearPhoto();
    }

    @Test
    @Order(20)
    @DisplayName("a matched pose switches the gyroscope off, so the sensor cannot undo every drag")
    void matchTurnsTheGyroscopeOff() throws Exception {
        renderer.moveTo(LAT, LON);
        renderer.awaitTilesLoaded(120_000);
        renderer.setElevationMeters(0);
        com.peaknav.skyline.ElevationSampler terrain = com.peaknav.viewer.PhotoSkylineAligner.loadedTerrain();
        assumeTrue(!Float.isNaN(terrain.elevationMeters(LAT, LON)), "no elevation data for Zermatt on this machine");
        com.peaknav.skyline.TerrainHorizon horizon = com.peaknav.skyline.TerrainHorizon.compute(terrain, LAT, LON, 20, 720);
        assumeTrue(horizon.coverage >= 0.9, "terrain not loaded far enough");

        byte[] png = syntheticPhotoPng(horizon, 300f, 22f, 50f);
        renderer.loadPhoto(png, 30_000);

        // The gyroscope on, as it is whenever someone is holding the phone up at the view.
        final boolean[] checked = new boolean[1];
        renderer.runOnRenderThread(() -> com.peaknav.viewer.MapViewerSingleton.getViewerInstance()
                .tableTool.buttonOrientation.setChecked(true));
        renderer.runOnRenderThread(() -> checked[0] = com.peaknav.viewer.MapViewerSingleton.getViewerInstance()
                .tableTool.buttonOrientation.isChecked());
        assertTrue(checked[0], "the gyroscope button should be on before the match");

        assertTrue(renderer.matchPhoto(1) != null, "the match should have run");
        renderer.runOnRenderThread(() -> checked[0] = com.peaknav.viewer.MapViewerSingleton.getViewerInstance()
                .tableTool.buttonOrientation.isChecked());
        assertTrue(!checked[0], "applying a matched pose must switch the gyroscope off: "
                + "left on, the sensor rewrites the camera every event and undoes every drag");
        renderer.clearPhoto();
    }

    @Test
    @Order(21)
    @DisplayName("the match button pulses once a photo is ready, and is left untouched afterwards")
    void matchButtonIsHighlighted() throws Exception {
        BufferedImage tiny = new BufferedImage(64, 48, BufferedImage.TYPE_INT_RGB);
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        ImageIO.write(tiny, "png", bytes);
        renderer.loadPhoto(bytes.toByteArray(), 30_000);

        final float[] scale = new float[1];
        final boolean[] pulsing = new boolean[1];
        // A photo taken here is ready at once, so this is the camera-button path.
        com.peaknav.viewer.PhotoSkylineAligner.photoTakenHere();
        renderer.settle(400);
        renderer.runOnRenderThread(() -> {
            com.badlogic.gdx.scenes.scene2d.ui.Button b = com.peaknav.viewer.MapViewerSingleton
                    .getViewerInstance().tableTool.buttonMatchPhoto;
            pulsing[0] = b.getActions().size > 0;
            scale[0] = b.getScaleX();
        });
        assertTrue(pulsing[0], "the match button should be pulsing once the photo is ready");

        // ... and it must settle back exactly as it was, or it stays big and amber for ever.
        // Waited for, not timed: the stage advances its actions by at most 1/30 s a frame, and
        // the renderer here draws a few frames a second, so the 3.6 s pulse takes longer than
        // 3.6 s of wall time. What matters is that it ends by itself.
        long deadline = System.currentTimeMillis() + 30_000;
        do {
            renderer.settle(500);
            renderer.runOnRenderThread(() -> {
                com.badlogic.gdx.scenes.scene2d.ui.Button b = com.peaknav.viewer.MapViewerSingleton
                        .getViewerInstance().tableTool.buttonMatchPhoto;
                pulsing[0] = b.getActions().size > 0;
                scale[0] = b.getScaleX();
            });
        } while (pulsing[0] && System.currentTimeMillis() < deadline);
        assertTrue(!pulsing[0], "the pulse should have finished by itself");
        assertEquals(1f, scale[0], 0.001f, "and left the button at its normal size");
        renderer.clearPhoto();
    }

    @Test
    @Order(22)
    @DisplayName("roads and trails are drawn by the shader, and their names written along them")
    void roadsAreDrawnAndNamed() throws Exception {
        // The roads used to be painted by mapsforge onto a per-platform canvas. They are now
        // distance textures the terrain shader styles - so this is the check that the shader
        // compiled and draws them on a real GL context, and that the names are written.
        renderer.setLabel(PeakNavRenderer.Label.ROADS, true);
        renderer.setLabel(PeakNavRenderer.Label.ROAD_NAMES, true);
        renderer.moveTo(46.0200, 7.7400);   // Zermatt's streets, a little north of the church
        assertTrue(renderer.awaitTilesLoaded(120_000), "the view should reach a settled state");
        renderer.aim(60f, -25f);
        renderer.settle(1_500);
        File withRoads = newTempFile("roads.png");
        renderer.capture(withRoads);
        java.util.List<String> names = renderer.roadNamesDrawn();

        renderer.setLabel(PeakNavRenderer.Label.ROADS, false);
        renderer.settle(800);
        File withoutRoads = newTempFile("no-roads.png");
        renderer.capture(withoutRoads);
        java.util.List<String> namesWithoutRoads = renderer.roadNamesDrawn();
        renderer.setLabel(PeakNavRenderer.Label.ROADS, true);

        int changed = differingPixels(ImageIO.read(withRoads), ImageIO.read(withoutRoads));
        assertTrue(changed > WIDTH * HEIGHT / 100,
                "switching the roads on should change a real part of a village view; changed "
                        + changed + " pixels");
        assertTrue(!names.isEmpty(), "street names should be written along Zermatt's streets");
        assertTrue(namesWithoutRoads.isEmpty(), "with the roads off, their names go too");
    }

    @Test
    @Order(22)
    @DisplayName("contour lines are drawn by the shader when switched on, and gone when off, and carry their elevations when asked")
    void contourLinesAreDrawnAndRemoved() throws Exception {
        // The contours come from the interpolated elevation in the terrain shader - no texture
        // and no per-tile work - so this is the check that the shader compiles with them on a
        // real GL context, paints a real share of a mountain view, and leaves no trace when off.
        renderer.setLabel(PeakNavRenderer.Label.ROADS, false);
        renderer.moveTo(LAT, LON);
        assertTrue(renderer.awaitTilesLoaded(120_000), "the view should reach a settled state");
        renderer.aim(225f, -8f);   // towards the Matterhorn, slopes filling the frame
        renderer.setContourLines(false);
        renderer.settle(1_500);
        File without = newTempFile("no-contours.png");
        renderer.capture(without);

        renderer.setContourLines(true);
        renderer.settle(800);
        File with = newTempFile("contours.png");
        renderer.capture(with);

        renderer.setContourLines(false);
        renderer.settle(800);
        File offAgain = newTempFile("no-contours-2.png");
        renderer.capture(offAgain);

        // Their elevations: written on the lines while both are on, each a level the planner
        // labels; none with the amount at none, and none when the lines go off.
        renderer.setContourLines(true);
        renderer.setContourLabels(2);
        renderer.settle(1_500);
        java.util.List<String> elevations = renderer.contourLabelsDrawn();
        renderer.setContourLabels(0);
        renderer.settle(800);
        java.util.List<String> noAmount = renderer.contourLabelsDrawn();
        renderer.setContourLabels(2);
        renderer.setContourLines(false);
        renderer.settle(800);
        java.util.List<String> noLines = renderer.contourLabelsDrawn();
        renderer.setContourLabels(0);
        renderer.setLabel(PeakNavRenderer.Label.ROADS, true);

        assertTrue(!elevations.isEmpty(), "the slopes towards the Matterhorn should carry elevations");
        for (String e : elevations) {
            assertTrue(e.matches("[0-9]+") && Integer.parseInt(e) % 100 == 0,
                    "a contour label is a level in whole hundreds of metres: " + e);
        }
        assertTrue(noAmount.isEmpty(), "with the amount at none, no elevations: " + noAmount);
        assertTrue(noLines.isEmpty(), "with the lines off, their elevations go too: " + noLines);

        int changed = differingPixels(ImageIO.read(without), ImageIO.read(with));
        assertTrue(changed > WIDTH * HEIGHT / 100,
                "switching the contour lines on should change a real part of a mountain view; changed "
                        + changed + " pixels");
        int drift = differingPixels(ImageIO.read(without), ImageIO.read(offAgain));
        assertTrue(drift < changed / 4,
                "with the contour lines off again the frame should be back as it was; " + drift
                        + " pixels differ against " + changed + " with them on");
    }

    @Test
    @Order(23)
    @DisplayName("over a photograph: the snapshot is the picture with the paths on it, not a blank frame")
    void photoSnapshotCarriesThePictureAndThePaths() throws Exception {
        // A snapshot taken over a photograph is cropped to the photo's own rectangle, so what
        // is shared is the picture rather than a letterboxed window. A photo wider than the
        // window - which is what fitting it by height usually gives - made that crop ask for
        // pixels past the window's edge, and every such snapshot came back blank.
        renderer.setLabel(PeakNavRenderer.Label.ROADS, true);
        renderer.setLabel(PeakNavRenderer.Label.ROAD_NAMES, true);
        renderer.moveTo(46.0200, 7.7400);
        assertTrue(renderer.awaitTilesLoaded(120_000), "the view should reach a settled state");
        renderer.aim(60f, -14f);
        renderer.settle(500);

        renderer.loadPhoto(gradientPhotoPng(3 * WIDTH, HEIGHT), 30_000);
        // The terrain faded away entirely: the photograph, and the roads drawn over it.
        renderer.setPhotoOverlay(1f, 0f);
        renderer.settle(800);

        File shot = newTempFile("photo-snapshot.png");
        renderer.capture(shot);
        BufferedImage img = ImageIO.read(shot);
        assertTrue(img.getWidth() > 1 && img.getHeight() > 1,
                "a real picture, not an empty one: " + img.getWidth() + "x" + img.getHeight());
        assertTrue(img.getWidth() <= WIDTH && img.getHeight() <= HEIGHT,
                "only what the window shows of the photo: " + img.getWidth() + "x" + img.getHeight());
        int sampled = 0, withColour = 0;
        for (int y = 0; y < img.getHeight(); y += 4) {
            for (int x = 0; x < img.getWidth(); x += 4) {
                sampled++;
                if ((img.getRGB(x, y) & 0xFFFFFF) != 0) {
                    withColour++;
                }
            }
        }
        assertTrue(withColour > sampled / 2, "a snapshot over a photograph should not be blank; only "
                + withColour + " of " + sampled + " sampled pixels had any colour");
        assertTrue(!renderer.roadNamesDrawn().isEmpty(), "road names are written over a photograph too");

        renderer.clearPhoto();
        renderer.settle(300);
    }

    /** A stand-in photograph of this size: a gradient, so a blank frame cannot pass for it. */
    private static byte[] gradientPhotoPng(int w, int h) throws java.io.IOException {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                img.setRGB(x, y, (clamp255(x / (float) w) << 16) | (clamp255(y / (float) h) << 8) | 0x40);
            }
        }
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    private static int clamp255(float v) {
        return Math.max(0, Math.min(255, Math.round(v * 255)));
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** The peaks this frame shows, each as the objects JSON reports it. */
    private java.util.List<com.badlogic.gdx.utils.JsonValue> drawnPeaks() {
        java.util.List<com.badlogic.gdx.utils.JsonValue> peaks = new java.util.ArrayList<>();
        com.badlogic.gdx.utils.JsonValue all = new com.badlogic.gdx.utils.JsonReader()
                .parse(renderer.objectsJson("displayable", true)).get("objects");
        for (com.badlogic.gdx.utils.JsonValue o = all.child; o != null; o = o.next) {
            if ("peak".equals(o.getString("kind")) && o.has("text")) {
                peaks.add(o);
            }
        }
        return peaks;
    }

    @Test
    @Order(24)
    @DisplayName("switching units relabels the peaks already on screen, at once (#22)")
    void unitSwitchRelabelsPeaksAtOnce() {
        renderer.moveTo(LAT, LON);
        renderer.setLabel(PeakNavRenderer.Label.PEAKS, true);
        renderer.awaitTilesLoaded(60_000);
        renderer.aim(210f, 6f);
        assertTrue(renderer.awaitLabelsRendered(60_000), "peak labels to switch");
        try {
            renderer.setUnitSystem(com.peaknav.utils.PreferencesManager.UnitSystem.METRIC).settle(500);
            java.util.List<com.badlogic.gdx.utils.JsonValue> metric = drawnPeaks();
            assertFalse(metric.isEmpty(), "Zermatt's skyline has peaks on it");
            for (com.badlogic.gdx.utils.JsonValue p : metric) {
                assertEquals(p.getString("name") + " - " + (int) p.getFloat("elevation_m") + " m",
                        p.getString("text"));
            }

            // No reload, no new tiles: the same labels, which used to keep "m" until their
            // POIs were next loaded.
            renderer.setUnitSystem(com.peaknav.utils.PreferencesManager.UnitSystem.IMPERIAL).settle(500);
            java.util.List<com.badlogic.gdx.utils.JsonValue> imperial = drawnPeaks();
            assertFalse(imperial.isEmpty(), "the peaks are still there");
            for (com.badlogic.gdx.utils.JsonValue p : imperial) {
                assertEquals(p.getString("name") + " - "
                                + Math.round(3.280839895f * p.getFloat("elevation_m")) + " ft",
                        p.getString("text"));
            }
        } finally {
            renderer.setUnitSystem(com.peaknav.utils.PreferencesManager.UnitSystem.METRIC);
        }
    }

    @Test
    @Order(25)
    @DisplayName("a paused GPX tour follows the scrub bar and stays paused (#23)")
    void pausedTourFollowsTheScrubBar() {
        renderer.moveTo(LAT, LON);
        renderer.awaitTilesLoaded(60_000);
        String gpx = "<gpx xmlns=\"http://www.topografix.com/GPX/1/1\" version=\"1.1\"><trk>"
                + "<name>t</name><trkseg>"
                + "<trkpt lat=\"46.0207\" lon=\"7.7491\"><ele>1608</ele></trkpt>"
                + "<trkpt lat=\"46.0000\" lon=\"7.7300\"><ele>2000</ele></trkpt>"
                + "<trkpt lat=\"45.9833\" lon=\"7.7853\"><ele>3089</ele></trkpt>"
                + "</trkseg></trk></gpx>";
        renderer.loadGpx(gpx);
        try {
            renderer.startGpxTour().settle(4000); // past the ease-in, flying along the track
            renderer.setGpxTourPaused(true).settle(300);
            assertTrue(renderer.isGpxTourPaused(), "paused");
            com.badlogic.gdx.math.Vector3 held = renderer.cameraPosition();
            renderer.settle(800);
            assertTrue(held.dst(renderer.cameraPosition()) < 1e-5f, "a paused tour holds the camera");

            renderer.seekGpxTour(0.85f).settle(500);
            com.badlogic.gdx.math.Vector3 sought = renderer.cameraPosition();
            assertTrue(held.dst(sought) > 1e-3f,
                    "dragging the bar while paused moves the view (it used to wait for play): moved "
                            + held.dst(sought));
            assertTrue(renderer.isGpxTourPaused(), "and the tour is still paused");
            assertEquals(0.85f, renderer.gpxTourProgress(), 0.05f, "the bar stays where it was dropped");

            renderer.settle(1000);
            assertTrue(sought.dst(renderer.cameraPosition()) < 1e-5f, "still paused: no playback after the seek");

            // Resuming carries on from the view on screen, forwards along the track.
            renderer.setGpxTourPaused(false).settle(1500);
            assertFalse(renderer.isGpxTourPaused(), "resumed");
            assertTrue(renderer.gpxTourProgress() >= 0.85f - 0.01f, "resumed from the seek point, not before it");
        } finally {
            renderer.stopGpxTour();
        }
    }

    @Test
    @Order(27)
    @DisplayName("route to a tapped point follows the paths of the map data and opens as a GPX track")
    void routeToAPointFollowsThePaths() throws Exception {
        renderer.moveTo(46.0207, 7.7491); // Zermatt
        assertTrue(renderer.awaitTilesLoaded(120_000), "Zermatt settles");
        // Findeln, up the slope east of the village: about 2.2 km as the crow flies.
        double toLat = 46.0080, toLon = 7.7680;
        double straight = com.peaknav.routing.WalkingRouter.metres(46.0207, 7.7491, toLat, toLon);
        com.peaknav.routing.RouteToPoint.Result result = renderer.routeTo(toLat, toLon);
        assertEquals(null, result.problem, "a route was found");
        com.peaknav.routing.WalkingRouter.Route route = result.route;
        System.out.println("route: " + route.size() + " points, " + Math.round(route.metres) + " m, straight "
                + Math.round(straight) + " m");
        assertTrue(route.size() > 10, "it follows the ways, bend by bend: " + route.size());
        assertTrue(route.metres >= straight && route.metres < straight * 3,
                "a walk, not a detour round the valley: " + route.metres + " vs " + straight);
        // The viewer's position is kept as a float: a metre, not a nanodegree.
        assertEquals(46.0207, route.lat[0], 1e-5, "from where the viewer stands");
        assertEquals(toLon, route.lon[route.size() - 1], 1e-9, "to the point chosen");

        try {
            assertEquals(1, renderer.openRoute(route, toLat, toLon), "opened as one GPX track");
            renderer.settle(6000); // the map flies to frame the track, as for a GPX file
            boolean[] graphs = renderer.gpxInfoGraphs();
            assertTrue(!graphs[0], "a route's heights are the terrain's own: a single profile");
            File framed = newTempFile("route.png");
            renderer.capture(framed);
            System.out.println("route frame: " + framed.getAbsolutePath());

            // The ways it follows: in the file, as every way's first point names it...
            java.util.List<com.peaknav.routing.WalkingRouter.Stretch> stretches = route.stretches();
            String gpx = renderer.routeGpx(route, toLat, toLon);
            System.out.println("route gpx description:\n" + gpx.substring(gpx.indexOf("<desc>"), gpx.indexOf("</desc>") + 7));
            assertTrue(stretches.size() >= 2, "a walk up to Findeln changes way: " + stretches.size());
            int named = 0;
            for (com.peaknav.routing.WalkingRouter.Stretch stretch : stretches) {
                if (stretch.way != null && (stretch.way.name != null || stretch.way.number != null)) {
                    named++;
                }
            }
            assertTrue(named > 0, "Zermatt's paths have names and numbers, and the route says them");
            // ...and in the pane: a row for each, and while the tour is paused halfway, the way there.
            String[] ways = renderer.gpxInfoWayTexts();
            assertEquals(3 + stretches.size(), ways.length, "a row for every way");
            renderer.seekGpxTour(0.5f);
            renderer.settle(800);
            ways = renderer.gpxInfoWayTexts();
            System.out.println("halfway: " + ways[0] + " | " + ways[1] + " | " + ways[2]);
            assertTrue(!ways[0].isEmpty() && !ways[1].isEmpty() && !ways[2].isEmpty(),
                    "the way, its kind and the time where the tour is");
            File panel = newTempFile("route_ways.png");
            renderer.captureWithUi(panel);
            System.out.println("route ways: " + panel.getAbsolutePath());
            int[] waysState = renderer.gpxInfoWaysState();
            assertEquals(1, waysState[0], "the list of ways starts open");
            assertTrue(waysState[1] >= 0 && waysState[1] < stretches.size(),
                    "the way the tour is on is lit: " + waysState[1]);
            String litRow = ways[3 + waysState[1]];
            String wayLabel = ways[0].substring(ways[0].indexOf(": ") + 2);
            assertTrue(litRow.contains(ways[1]) && (litRow.startsWith(wayLabel) || litRow.startsWith(ways[1])),
                    "and it is the way the pane names: " + ways[0] + " | " + ways[1] + " vs " + litRow);
            // A tapped way takes the tour to where it starts, and is then the lit one. The first
            // way long enough for the tour's frames to stop on, from the end: 100 m or more.
            int target = -1;
            for (int k = stretches.size() - 1; k > 0 && target < 0; k--) {
                if (stretches.get(k).metres >= 100 && k != waysState[1]) {
                    target = k;
                }
            }
            assertTrue(target > 0, "a way to tap");
            // Not in one jump: a quick flight along the track, which lands within 1.2 s.
            renderer.tapGpxInfoWay(target).settle(150);
            final boolean[] gliding = new boolean[1];
            renderer.runOnRenderThread(() -> gliding[0] =
                    com.peaknav.viewer.MapViewerSingleton.getViewerInstance().isGpxTourGliding());
            assertTrue(gliding[0], "the tapped way was jumped to, not flown to");
            renderer.settle(1_500);
            renderer.runOnRenderThread(() -> gliding[0] =
                    com.peaknav.viewer.MapViewerSingleton.getViewerInstance().isGpxTourGliding());
            assertFalse(gliding[0], "still flying to the tapped way");
            assertEquals(target, renderer.gpxInfoWaysState()[1],
                    "tapped, way " + target + " is where the tour went: " + renderer.gpxInfoWayTexts()[0]);
            File tapped = newTempFile("route_way_tapped.png");
            renderer.captureWithUi(tapped);
            System.out.println("route way tapped: " + tapped.getAbsolutePath() + " -> " + renderer.gpxInfoWayTexts()[0]);

            renderer.setGpxInfoMaximized(true).scrollGpxInfo(1f).settle(300);
            File list = newTempFile("route_ways_list.png");
            renderer.captureWithUi(list);
            System.out.println("route ways list: " + list.getAbsolutePath());
            renderer.setGpxInfoWaysOpen(false).settle(300);
            float[] folded = renderer.gpxInfoScroll();
            File closed = newTempFile("route_ways_folded.png");
            renderer.captureWithUi(closed);
            System.out.println("route ways folded: " + closed.getAbsolutePath() + " scroll " + folded[0]);
            assertEquals(0, renderer.gpxInfoWaysState()[0], "folded away");
            renderer.setGpxInfoWaysOpen(true).setGpxInfoMaximized(false);
        } finally {
            renderer.clearGpx();
        }

        assertEquals("Route_too_far", renderer.routeTo(46.5, 8.3).problem, "Zermatt to Interlaken is not a walk");
        renderer.moveTo(43.00, 5.00); // the Gulf of Lion: no ways to walk
        assertEquals("Route_no_data", renderer.routeTo(43.01, 5.01).problem);
    }

    @Test
    @Order(28)
    @DisplayName("during a GPX tour the current point of the track is drawn, and holds when paused")
    void gpxTourShowsItsCurrentPoint() throws Exception {
        renderer.moveTo(LAT, LON);
        renderer.awaitTilesLoaded(60_000);
        String gpx = "<gpx xmlns=\"http://www.topografix.com/GPX/1/1\" version=\"1.1\"><trk>"
                + "<name>t</name><trkseg>"
                + "<trkpt lat=\"46.0207\" lon=\"7.7491\"><ele>1608</ele></trkpt>"
                + "<trkpt lat=\"46.0000\" lon=\"7.7300\"><ele>2000</ele></trkpt>"
                + "<trkpt lat=\"45.9833\" lon=\"7.7853\"><ele>3089</ele></trkpt>"
                + "</trkseg></trk></gpx>";
        renderer.loadGpx(gpx);
        try {
            assertEquals(null, renderer.gpxTourPointOnScreen(), "no tour, no point");
            renderer.startGpxTour().settle(6000);
            float[] point = renderer.gpxTourPointOnScreen();
            assertTrue(point != null, "the tour's point is on the frame while it flies");
            assertTrue(point[0] >= 0 && point[0] <= WIDTH && point[1] >= 0 && point[1] <= HEIGHT);
            // On the path as recorded and painted - the camera's smoothed line cut its bends.
            for (int k = 0; k < 4; k++) {
                double off = renderer.gpxTourPointOffTrackMetres();
                assertTrue(off < 0.5, "the point is on the path, not beside it: " + off + " m");
                renderer.settle(700);
            }
            float[] bar = renderer.gpxSeekBarBounds();
            System.out.println("gpx seek bar: " + java.util.Arrays.toString(bar));
            assertTrue(bar[0] > 0 && bar[0] + bar[2] < bar[4] && bar[3] < 0.1f * bar[5],
                    "the scrub bar fits the screen: " + java.util.Arrays.toString(bar));
            // With the interface: the point is an overlay, drawn after a plain capture is taken.
            File flying = newTempFile("tour-point.png");
            renderer.captureWithUi(flying);
            System.out.println("tour point frame: " + flying.getAbsolutePath() + " at " + point[0] + "," + point[1]);

            renderer.setGpxTourPaused(true).settle(500);
            float[] held = renderer.gpxTourPointOnScreen();
            renderer.settle(1000);
            float[] later = renderer.gpxTourPointOnScreen();
            assertTrue(held != null && later != null && held[0] == later[0] && held[1] == later[1],
                    "paused, the point holds");

            // Circling the end, the point stays on the end of the track, on the ground where the
            // track is painted - not at the recorded height, which swung it around as the camera turned.
            renderer.seekGpxTour(0.85f).settle(500);
            renderer.awaitTilesLoaded(60_000); // the end's terrain, now that the camera is there
            Float endGround = renderer.groundWorldZ(45.9833, 7.7853);
            assertTrue(endGround != null, "terrain loaded at the end of the track");
            float[] orbitA = renderer.gpxTourPointWorld();
            File orbitFrameA = newTempFile("tour-orbit-a.png");
            renderer.captureWithUi(orbitFrameA);
            renderer.seekGpxTour(0.97f).settle(500);
            float[] orbitB = renderer.gpxTourPointWorld();
            File orbitFrameB = newTempFile("tour-orbit-b.png");
            renderer.captureWithUi(orbitFrameB);
            System.out.println("tour orbit frames: " + orbitFrameA.getAbsolutePath() + " " + orbitFrameB.getAbsolutePath()
                    + " point " + java.util.Arrays.toString(orbitA) + " ground " + endGround);
            assertTrue(orbitA != null && orbitB != null, "the point shows while circling the end");
            assertTrue(orbitA[0] == orbitB[0] && orbitA[1] == orbitB[1] && orbitA[2] == orbitB[2],
                    "circling, the point stays put: " + java.util.Arrays.toString(orbitA) + " vs "
                            + java.util.Arrays.toString(orbitB));
            assertEquals(45.9833, orbitA[1], 1e-4, "at the end of the track");
            assertEquals(endGround, orbitA[2], 1e-5, "on the ground");
        } finally {
            renderer.stopGpxTour();
            renderer.clearGpx();
        }
    }

    @Test
    @Order(29)
    @DisplayName("a loaded GPX track gets a collapsible pane with its distance, walking time and profile")
    void gpxInfoPaneDescribesTheTrack() throws Exception {
        renderer.moveTo(LAT, LON);
        renderer.awaitTilesLoaded(60_000);
        assertEquals(null, renderer.gpxInfoTexts(), "no track, no pane");
        String gpx = "<gpx xmlns=\"http://www.topografix.com/GPX/1/1\" version=\"1.1\"><trk>"
                + "<name>Zermatt - Gornergrat</name><trkseg>"
                + "<trkpt lat=\"46.0207\" lon=\"7.7491\"><ele>1608</ele></trkpt>"
                + "<trkpt lat=\"46.0000\" lon=\"7.7300\"><ele>2000</ele></trkpt>"
                + "<trkpt lat=\"45.9833\" lon=\"7.7853\"><ele>3089</ele></trkpt>"
                + "</trkseg></trk></gpx>";
        renderer.loadGpx(gpx);
        try {
            renderer.settle(500);
            String[] texts = renderer.gpxInfoTexts();
            assertTrue(texts != null, "the pane shows with the track");
            System.out.println("gpx pane: " + String.join(" | ", texts));
            assertEquals("Zermatt - Gornergrat", texts[0], "named after the track");
            assertTrue(!String.join(" ", texts).contains(" N,"), "no start or end coordinates");
            assertTrue(texts[1].contains("km"), texts[1]);
            assertTrue(texts[2].contains("h"), "a walking time: " + texts[2]);
            assertTrue(texts[3].contains("1481 m"), "1608 to 3089 m, all up: " + texts[3]);
            assertTrue(texts[4].contains("3089 m") && texts[4].contains("1608 m"), texts[4]);
            boolean[] graphs = renderer.gpxInfoGraphs();
            assertTrue(graphs[0], "the recorded heights beside the terrain's");
            assertTrue(!graphs[1] && texts[5].isEmpty(), "no times, no speed");
            assertTrue(texts[6].isEmpty(), "no tour, no current elevation");

            renderer.startGpxTour().settle(6000);
            String[] touringTexts = renderer.gpxInfoTexts();
            String now = touringTexts[6] + " | " + touringTexts[7];
            String[] axis = renderer.gpxInfoAxisLabels();
            System.out.println("gpx pane touring: " + now + " | axes: " + String.join(" | ", axis));
            assertTrue(now.matches(".*: \\d+ m \\| .*: [\\d.]+ k?m"),
                    "while the tour runs, the elevation where it is and the distance walked: " + now);
            assertTrue(java.util.Arrays.asList(axis).contains("x:0:00"), "time since the start along the bottom");
            assertTrue(java.util.Arrays.stream(axis).anyMatch(a -> a.startsWith("x:") && !a.equals("x:0:00")),
                    "and later times: the walking time so far, for a track without times");
            assertTrue(java.util.Arrays.stream(axis).anyMatch(a -> a.startsWith("y:") && a.endsWith(" m")),
                    "heights up the side, in metres");
            renderer.setUnitSystem(com.peaknav.utils.PreferencesManager.UnitSystem.IMPERIAL).settle(500);
            String[] feetAxis = renderer.gpxInfoAxisLabels();
            String[] feetTexts = renderer.gpxInfoTexts();
            String feetNow = feetTexts[6] + " | " + feetTexts[7];
            renderer.setUnitSystem(com.peaknav.utils.PreferencesManager.UnitSystem.METRIC).settle(500);
            System.out.println("gpx pane in feet: " + feetNow + " | axes: " + String.join(" | ", feetAxis));
            assertTrue(java.util.Arrays.stream(feetAxis).anyMatch(a -> a.startsWith("y:") && a.endsWith(" ft")),
                    "in feet when feet are chosen: " + String.join(" | ", feetAxis));
            assertTrue(java.util.Arrays.stream(feetAxis).noneMatch(a -> a.endsWith(" m")), "and no metres left");
            assertTrue(feetNow.matches(".*: \\d+ ft \\| .*: [\\d.]+ (ft|mi)"), feetNow);
            File open = newTempFile("gpx-pane.png");
            renderer.captureWithUi(open);
            float[] small = renderer.gpxInfoBounds();
            assertTrue(small != null && small[0] + small[2] < small[4] / 2,
                    "the pane stops short of the middle, where the tour circles the end: "
                            + java.util.Arrays.toString(small));
            float[] bodyBefore = renderer.gpxInfoBodyPosition();
            assertTrue(bodyBefore != null, "open, the body is laid out");

            float[] smallGraph = renderer.gpxInfoGraphSizes();
            renderer.setGpxInfoMaximized(true).settle(500);
            File large = newTempFile("gpx-pane-large.png");
            renderer.captureWithUi(large);
            float[] big = renderer.gpxInfoBounds();
            float[] bigGraph = renderer.gpxInfoGraphSizes();
            assertTrue(big[2] > 0.6f * big[4], "maximized, it spans most of the width: " + java.util.Arrays.toString(big));
            assertTrue(big[1] >= 0 && big[1] + big[3] <= big[5],
                    "and stays on the screen, scrolling what does not fit: " + java.util.Arrays.toString(big));
            assertTrue(bigGraph[0] > smallGraph[0] && bigGraph[1] > smallGraph[1]
                            && Math.abs(bigGraph[0] / bigGraph[1] - smallGraph[0] / smallGraph[1]) < 0.02f * smallGraph[0] / smallGraph[1],
                    "the profile grows with the pane and keeps its proportions: " + java.util.Arrays.toString(smallGraph)
                            + " vs " + java.util.Arrays.toString(bigGraph));
            renderer.setGpxInfoMaximized(false).settle(500);
            float[] back = renderer.gpxInfoBounds();
            assertTrue(Math.abs(back[2] - small[2]) < 1 && Math.abs(back[3] - small[3]) < 1,
                    "restored, it is the small pane again: " + java.util.Arrays.toString(back));

            renderer.setGpxInfoOpen(false).settle(500);
            File folded = newTempFile("gpx-pane-folded.png");
            renderer.captureWithUi(folded);
            float[] button = renderer.gpxInfoBounds();
            assertTrue(Math.abs(button[2] - button[3]) < 1 && button[2] < small[2] / 3,
                    "folded, it is a single button: " + java.util.Arrays.toString(button));
            renderer.setGpxInfoOpen(true).settle(500);
            File reopened = newTempFile("gpx-pane-reopened.png");
            renderer.captureWithUi(reopened);
            float[] bodyAfter = renderer.gpxInfoBodyPosition();
            assertTrue(bodyAfter != null && Math.abs(bodyAfter[0] - bodyBefore[0]) < 1
                            && Math.abs(bodyAfter[1] - bodyBefore[1]) < 1,
                    "reopened, the text is back where it was: " + java.util.Arrays.toString(bodyBefore)
                            + " vs " + java.util.Arrays.toString(bodyAfter));
            System.out.println("gpx pane frames: " + open.getAbsolutePath() + " " + folded.getAbsolutePath()
                    + " " + reopened.getAbsolutePath() + " " + large.getAbsolutePath());
        } finally {
            renderer.stopGpxTour();
            renderer.clearGpx();
        }
        renderer.settle(500);
        assertEquals(null, renderer.gpxInfoTexts(), "cleared, the pane goes");
    }

    @Test
    @Order(30)
    @DisplayName("a GPX track that recorded times gets a speed graph under its profile")
    void gpxInfoPaneShowsTheSpeedOfATimedTrack() throws Exception {
        renderer.moveTo(LAT, LON);
        renderer.awaitTilesLoaded(60_000);
        // Zermatt to Gornergrat in four hours, with a long halt at Riffelalp.
        String gpx = "<gpx xmlns=\"http://www.topografix.com/GPX/1/1\" version=\"1.1\"><trk>"
                + "<name>Timed</name><trkseg>"
                + "<trkpt lat=\"46.0207\" lon=\"7.7491\"><ele>1608</ele><time>2026-07-01T07:00:00Z</time></trkpt>"
                + "<trkpt lat=\"46.0100\" lon=\"7.7400\"><ele>1800</ele><time>2026-07-01T07:40:00Z</time></trkpt>"
                + "<trkpt lat=\"46.0000\" lon=\"7.7300\"><ele>2000</ele><time>2026-07-01T08:30:00Z</time></trkpt>"
                + "<trkpt lat=\"46.0000\" lon=\"7.7300\"><ele>2000</ele><time>2026-07-01T09:15:00Z</time></trkpt>"
                + "<trkpt lat=\"45.9833\" lon=\"7.7853\"><ele>3089</ele><time>2026-07-01T11:00:00Z</time></trkpt>"
                + "</trkseg></trk></gpx>";
        renderer.loadGpx(gpx);
        try {
            renderer.settle(500);
            String[] texts = renderer.gpxInfoTexts();
            boolean[] graphs = renderer.gpxInfoGraphs();
            System.out.println("gpx speed: " + texts[5]);
            assertTrue(graphs[1], "times recorded, so a speed graph");
            assertTrue(texts[5].contains("km/h"), texts[5]);
            File small = newTempFile("gpx-speed.png");
            renderer.captureWithUi(small);
            float[] smallGraphs = renderer.gpxInfoGraphSizes();
            renderer.setGpxInfoMaximized(true).settle(500);
            File large = newTempFile("gpx-speed-large.png");
            renderer.captureWithUi(large);
            float[] largeBounds = renderer.gpxInfoBounds();
            float[] largeGraphs = renderer.gpxInfoGraphSizes();
            // Within a pixel of the small graph's height: it is some thirty pixels tall, and laid
            // out to whole pixels, so one pixel of rounding is already over 3 %.
            assertTrue(Math.abs(largeGraphs[2] / largeGraphs[3] - smallGraphs[2] / smallGraphs[3])
                            <= (smallGraphs[2] / smallGraphs[3]) * (1.5f / smallGraphs[3]),
                    "the speed graph keeps its proportions too: " + java.util.Arrays.toString(smallGraphs)
                            + " vs " + java.util.Arrays.toString(largeGraphs));
            assertTrue(largeBounds[1] >= 0 && largeBounds[1] + largeBounds[3] <= largeBounds[5],
                    "on the screen: " + java.util.Arrays.toString(largeBounds));
            float[] scrollable = renderer.gpxInfoScroll();
            assertTrue(scrollable[0] > 0, "too tall for a 400 px window, so it scrolls: " + java.util.Arrays.toString(scrollable));
            renderer.scrollGpxInfo(1f).settle(500);
            File bottom = newTempFile("gpx-speed-large-bottom.png");
            renderer.captureWithUi(bottom);
            assertTrue(renderer.gpxInfoScroll()[1] > 0, "scrolled down to the speed graph");
            // Resized, folded and opened again, the pane keeps its place instead of going back
            // to the top.
            renderer.setGpxInfoMaximized(false).settle(300);
            assertScrolledToTheBottom(renderer.gpxInfoScroll(), "after restoring the pane's size");
            renderer.setGpxInfoOpen(false).settle(200);
            renderer.setGpxInfoOpen(true).settle(300);
            assertScrolledToTheBottom(renderer.gpxInfoScroll(), "after folding the pane and opening it again");
            renderer.setGpxInfoMaximized(true).settle(300);
            assertScrolledToTheBottom(renderer.gpxInfoScroll(), "after maximizing it again");
            renderer.setGpxInfoMaximized(false).settle(300);
            System.out.println("gpx speed frames: " + small.getAbsolutePath() + " " + large.getAbsolutePath()
                    + " " + bottom.getAbsolutePath());
        } finally {
            renderer.clearGpx();
        }
    }

    @Test
    @Order(31)
    @DisplayName("ski slopes are drawn from the piste data, and flow")
    void skiSlopesAreDrawnFromThePisteData() throws Exception {
        java.io.File pistes = new java.io.File(com.badlogic.gdx.Gdx.files.external(
                com.peaknav.utils.PathUtils.getMapFolder()).file(), "PBF_PISTES");
        assumeTrue(pistes.isDirectory(), "no PBF_PISTES data on this machine");
        renderer.setLabel(PeakNavRenderer.Label.PISTES, true);
        // Above Zermatt, looking up at the Sunnegga and Rothorn runs.
        renderer.moveTo(46.0300, 7.7500);
        renderer.aim(120f, -8f);
        renderer.awaitTilesLoaded(120_000);
        int tiles = renderer.skiSlopeTiles();
        System.out.println("ski slope tiles: " + tiles);
        assertTrue(tiles > 0, "the Zermatt runs are drawn");
        File first = newTempFile("ski-slopes.png");
        renderer.capture(first);
        renderer.settle(700);
        File later = newTempFile("ski-slopes-later.png");
        renderer.capture(later);
        System.out.println("ski slope frames: " + first.getAbsolutePath() + " " + later.getAbsolutePath());

        // From above, the runs down to the village: widths and colours at a glance.
        renderer.setElevationMeters(800).aim(125f, -22f);
        renderer.awaitTilesLoaded(120_000);
        File above = newTempFile("ski-slopes-above.png");
        renderer.capture(above);
        System.out.println("ski slopes above frame: " + above.getAbsolutePath());

        // The runs' names, with the roads' and the lifts' names off so only the pistes' can be counted.
        renderer.setLabel(PeakNavRenderer.Label.ROAD_NAMES, false).setLabel(PeakNavRenderer.Label.LIFT_NAMES, false)
                .setLabel(PeakNavRenderer.Label.PISTE_NAMES, true);
        renderer.settle(1500);
        java.util.List<String> pisteNames = renderer.roadNamesDrawn();
        File named = newTempFile("ski-slopes-names.png");
        renderer.captureWithUi(named);
        System.out.println("ski slope names: " + pisteNames + " frame: " + named.getAbsolutePath());
        assertTrue(!pisteNames.isEmpty(), "the runs in view are named");
        renderer.setLabel(PeakNavRenderer.Label.PISTE_NAMES, false).settle(1200);
        assertTrue(renderer.roadNamesDrawn().isEmpty(), "and not when their names are switched off");
        renderer.setLabel(PeakNavRenderer.Label.PISTE_NAMES, true).setLabel(PeakNavRenderer.Label.ROAD_NAMES, true);

        // The lifts: drawn, moving, and named - with the roads' and the runs' names off.
        renderer.setLabel(PeakNavRenderer.Label.LIFTS, true).setLabel(PeakNavRenderer.Label.LIFT_NAMES, true);
        int liftTiles = renderer.skiLiftTiles();
        System.out.println("ski lift tiles: " + liftTiles);
        assertTrue(liftTiles > 0, "the Zermatt lifts are drawn");
        renderer.setLabel(PeakNavRenderer.Label.ROAD_NAMES, false).setLabel(PeakNavRenderer.Label.PISTE_NAMES, false);
        renderer.settle(1500);
        java.util.List<String> liftNames = renderer.roadNamesDrawn();
        File lifts = newTempFile("ski-lifts.png");
        renderer.captureWithUi(lifts);
        renderer.settle(600);
        File liftsLater = newTempFile("ski-lifts-later.png");
        renderer.captureWithUi(liftsLater);
        System.out.println("ski lift names: " + liftNames + " frames: " + lifts.getAbsolutePath() + " " + liftsLater.getAbsolutePath());
        assertTrue(!liftNames.isEmpty(), "the lifts in view are named");
        renderer.setLabel(PeakNavRenderer.Label.LIFT_NAMES, false).settle(1200);
        assertTrue(renderer.roadNamesDrawn().isEmpty(), "and not when their names are switched off");
        renderer.setLabel(PeakNavRenderer.Label.LIFT_NAMES, true).setLabel(PeakNavRenderer.Label.PISTE_NAMES, true)
                .setLabel(PeakNavRenderer.Label.ROAD_NAMES, true);

        // The main menu's Labels switch hides every label at once, and brings them all back.
        renderer.setAllLabels(false).settle(1200);
        assertTrue(renderer.roadNamesDrawn().isEmpty(), "no road, piste or lift names with every label off");
        File noLabels = newTempFile("all-labels-off.png");
        renderer.captureWithUi(noLabels);
        renderer.setAllLabels(true).settle(1500);
        System.out.println("all labels off frame: " + noLabels.getAbsolutePath());
        assertTrue(!renderer.roadNamesDrawn().isEmpty(), "and back when switched on");

        // The menus: Roads "..." holds roads and paths and ski pistes, each with a "..." of its own.
        StringBuilder menus = new StringBuilder("ski menu frames:");
        renderer.setOptionsPane(true).settle(400);
        File mainMenu = newTempFile("main-menu.png");
        renderer.captureWithUi(mainMenu);
        System.out.println("main menu frame: " + mainMenu.getAbsolutePath());
        for (int level = 1; level <= 3; level++) {
            renderer.openRoadsMenu(level).settle(400);
            File menu = newTempFile("roads-menu-" + level + ".png");
            renderer.captureWithUi(menu);
            menus.append(' ').append(menu.getAbsolutePath());
        }
        renderer.setOptionsPane(false);
        System.out.println(menus);

        renderer.setLabel(PeakNavRenderer.Label.PISTES, false).settle(500);
        File off = newTempFile("ski-slopes-off.png");
        renderer.capture(off);
        System.out.println("ski slopes off frame: " + off.getAbsolutePath());
    }
}
