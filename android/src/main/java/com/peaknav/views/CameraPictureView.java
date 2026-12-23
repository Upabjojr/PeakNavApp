package com.peaknav.views;

import static android.app.Activity.RESULT_OK;
import static com.peaknav.utils.PeakNavUtils.getC;
import static com.peaknav.utils.PeakNavUtils.getNativeScreenCaller;
import static com.peaknav.utils.PeakNavUtils.s;
import static com.peaknav.utils.PeakNavUtils.setBytesAsBackgroundImage;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Size;
import android.view.LayoutInflater;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.ActivityCompat;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentActivity;

import com.peaknav.R;
import com.peaknav.compatibility.NativeScreenCallerAndroid;

import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * The viewfinder: a preview of the rear camera, a shutter, and a way into the gallery.
 *
 * <p>Written on camera2. Until December 2026 this was the old {@code android.hardware.Camera}
 * with nothing set but the photo's size, and three things followed from that (issue #161).
 * No focus mode was asked for, and the default one focuses only when told to, which nothing
 * did: the lens stayed wherever it had been left, and a landscape came out soft. No preview
 * size was asked for either, so the driver's default - often 640x480 - was stretched over
 * the screen. And the view was laid out 4:3 on the screen's height whichever way the phone
 * was held: upright, that is three times wider than the screen, so the viewfinder showed a
 * distorted middle slice of what the lens saw and looked like a longer lens than it was.
 */
public class CameraPictureView extends Fragment {

    private static final int PICK_IMAGE = 159;
    /**
     * The longest edge a photo may have, in pixels. Twice the width of the widest phone screen,
     * and four times what the skyline match looks at, which is as much detail as anything here
     * can use; see the note in prepareCamera for what the size is really guarding against.
     */
    private static final int MAX_PICTURE_EDGE = 2048;
    /**
     * The largest preview asked for, long edge by short edge. Every camera2 device has to
     * manage a preview up to 1080p next to a JPEG of any size; beyond it, not all do.
     */
    private static final int MAX_PREVIEW_LONG = 1920, MAX_PREVIEW_SHORT = 1080;
    /** How long the shutter waits for the lens to settle before taking the photo anyway. */
    private static final long FOCUS_TIMEOUT_MS = 1500;

    /**
     * The photo's size, of the {@code {width, height}} pairs the camera offers: the largest in
     * area with both edges within {@code maxEdge}, of the 4:3 ones - the viewfinder's shape -
     * if there are any. The lists often hold one width in two shapes (2048x1536 and
     * 2048x1152), in no set order, and the widest was taken, whichever came first: on a phone
     * listing the 16:9 one first, the photo lost the top and bottom of what the viewfinder
     * framed, and the top is where the skyline is. With every size above the ceiling, the
     * smallest in area, of the 4:3 ones again if any.
     */
    static int[] choosePictureSize(int[][] sizes, int maxEdge) {
        return chooseSize(sizes, maxEdge, maxEdge, 4, 3);
    }

    /**
     * The preview's size: the largest that fits 1080p, in the photo's own shape if the camera
     * has one, so that the viewfinder frames what the photo will hold.
     */
    static int[] choosePreviewSize(int[][] sizes, int[] picture) {
        return chooseSize(sizes, MAX_PREVIEW_LONG, MAX_PREVIEW_SHORT,
                Math.max(picture[0], picture[1]), Math.min(picture[0], picture[1]));
    }

    /**
     * Of {@code {width, height}} pairs: the largest in area whose long edge is within
     * {@code maxLong} and short edge within {@code maxShort}, of those shaped
     * {@code aspectLong:aspectShort} if there are any. With none that fits, the smallest in
     * area, of that shape again if any. Null for an empty list.
     */
    static int[] chooseSize(int[][] sizes, int maxLong, int maxShort, int aspectLong, int aspectShort) {
        int[] best = null;
        boolean bestFits = false;
        boolean bestShaped = false;
        for (int[] size : sizes) {
            int longEdge = Math.max(size[0], size[1]);
            int shortEdge = Math.min(size[0], size[1]);
            boolean fits = longEdge <= maxLong && shortEdge <= maxShort;
            boolean shaped = (long) aspectShort * longEdge == (long) aspectLong * shortEdge;
            long area = (long) size[0] * size[1];
            boolean better;
            if (best == null || fits != bestFits) {
                better = best == null || fits;
            } else if (shaped != bestShaped) {
                better = shaped;
            } else {
                long bestArea = (long) best[0] * best[1];
                better = fits ? area > bestArea : area < bestArea;
            }
            if (better) {
                best = size;
                bestFits = fits;
                bestShaped = shaped;
            }
        }
        return best;
    }

    /**
     * The focus mode to run the preview in, of those the camera lists. Continuous focus for
     * photos keeps the scene sharp on its own, which is what a viewfinder pointed at a ridge
     * wants; a camera with only single-shot focus is focused at the shutter; one with a fixed
     * lens has nothing to set.
     */
    static int chooseFocusMode(int[] available) {
        int best = CameraMetadata.CONTROL_AF_MODE_OFF;
        if (available != null) {
            for (int mode : available) {
                if (mode == CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE) {
                    return mode;
                }
                if (mode == CameraMetadata.CONTROL_AF_MODE_AUTO) {
                    best = mode;
                }
            }
        }
        return best;
    }

    /**
     * How far the sensor's picture has to be turned clockwise to stand upright, in degrees,
     * with the screen turned {@code displayDegrees} from its natural position.
     */
    static int uprightRotation(int sensorOrientation, int displayDegrees, boolean frontFacing) {
        int turned = frontFacing ? sensorOrientation + displayDegrees : sensorOrientation - displayDegrees;
        return ((turned % 360) + 360) % 360;
    }

    /**
     * The largest {@code {width, height}} of the given shape inside a box, for the viewfinder:
     * the whole preview shown, undistorted, with bars where the box is another shape.
     */
    static int[] fitInside(int boxWidth, int boxHeight, int shapeWidth, int shapeHeight) {
        if ((long) boxWidth * shapeHeight <= (long) boxHeight * shapeWidth) {
            return new int[] {boxWidth, (int) ((long) boxWidth * shapeHeight / shapeWidth)};
        }
        return new int[] {(int) ((long) boxHeight * shapeWidth / shapeHeight), boxHeight};
    }

    private SurfaceView surfaceView;
    private Button shutter;
    /** The main thread's: every camera callback runs there, so none of this needs a lock. */
    private final Handler handler = new Handler(Looper.getMainLooper());

    /**
     * Opening and closing the camera, off the main thread and in order.
     *
     * <p>Closing is a synchronous call into the phone's camera service, and on some phones it
     * takes seconds: a 1.3.3 user's phone was reported as not responding with the main thread
     * inside {@code Camera.release()} as the screen was taken down, and {@code
     * CameraDevice.close()} makes the same kind of call. Opens go through the same thread so
     * that leaving the screen and coming straight back waits for the close to finish, instead
     * of finding the camera still held.
     */
    private static final java.util.concurrent.ExecutorService CAMERA_IO =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "camera-io");
                t.setDaemon(true);
                return t;
            });

    private CameraManager cameraManager;
    private String cameraId;
    private int sensorOrientation = 90;
    private boolean frontFacing;
    private int focusMode = CameraMetadata.CONTROL_AF_MODE_OFF;
    private int[] previewSize;
    private int[] pictureSize;

    private CameraDevice cameraDevice;
    private CameraCaptureSession session;
    private ImageReader imageReader;
    private boolean opening;
    /** Set by the first tap of the shutter, so the second one is ignored rather than obeyed. */
    private boolean pictureRequested;
    /** Between the shutter and the lens reporting that it has settled, or the timeout. */
    private boolean awaitingFocus;
    private boolean stillRequested;
    /** finish() pops whatever is on top of the stack, so it must run once per fragment. */
    private boolean finished;

    @Override
    public void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        if (requestCode == PICK_IMAGE && resultCode == RESULT_OK) {
            if (data != null && data.getData() != null) {
                // The map's "Loading..." screen while the worker reads and decodes.
                if (getC() != null && getC().getMapViewerScreen() != null) {
                    getC().getMapViewerScreen().setPhotoLoading(true);
                }
                // Read now: finish() below pops this fragment, and on a busy executor the
                // task ran after that, found no activity, and dropped the photo unsaid.
                final FragmentActivity activity = getActivity();
                getC().submitExecutorGeneric(() -> {
                    if (activity == null) {
                        if (getC().getMapViewerScreen() != null) {
                            getC().getMapViewerScreen().setPhotoLoading(false);
                        }
                        return;
                    }
                    // Any failure here (detached fragment, unreadable URI, corrupt
                    // image) must not escape: an uncaught exception on this worker
                    // thread would trip the app's global handler and System.exit.
                    try {
                        byte[] bytes = com.peaknav.utils.ImportedFiles.read(
                                activity.getContentResolver(), data.getData());
                        byte[] readable = bytes == null ? null
                                : com.peaknav.utils.ImportedFiles.asReadableImage(activity, bytes);
                        if (readable == null) {
                            // No stream, or no picture: said, and "Loading..." taken down -
                            // it stayed up for good.
                            if (getC().getMapViewerScreen() != null) {
                                getC().getMapViewerScreen().setPhotoLoading(false);
                            }
                            activity.runOnUiThread(() -> android.widget.Toast.makeText(activity,
                                    com.peaknav.utils.PeakNavUtils.s("Share_unreadable"),
                                    android.widget.Toast.LENGTH_LONG).show());
                            return;
                        }
                        setBytesAsBackgroundImage(readable);
                        com.peaknav.viewer.PhotoSkylineAligner.photoTakenHere();
                    } catch (Exception e) {
                        e.printStackTrace();
                        if (getC().getMapViewerScreen() != null) {
                            getC().getMapViewerScreen().setPhotoLoading(false);
                        }
                    }
                });
            }
            finish();
        }
        super.onActivityResult(requestCode, resultCode, data);
    }


    public CameraPictureView() {
    }

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {

        View view = inflater.inflate(R.layout.fragment_camera_picture_view, container, false);

        if (getActivity() == null || ActivityCompat.checkSelfPermission(getActivity(), Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            finish();
            return view;
        }

        surfaceView = view.findViewById(R.id.surface_view);
        // The viewfinder takes the preview's shape whenever its box changes, which with this
        // activity handling rotation itself is also when the phone is turned.
        ((View) surfaceView.getParent()).addOnLayoutChangeListener(
                (v, l, t, r, b, ol, ot, or, ob) -> handler.post(this::fitViewfinder));

        surfaceView.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(@NonNull SurfaceHolder holder) {
                if (!prepareCamera()) {
                    cameraUnavailable();
                    return;
                }
                // The buffers at the size the camera will fill; surfaceChanged follows.
                holder.setFixedSize(previewSize[0], previewSize[1]);
                fitViewfinder();
            }

            @Override
            public void surfaceChanged(@NonNull SurfaceHolder holder, int format, int width, int height) {
                if (previewSize == null || width != previewSize[0] || height != previewSize[1]) {
                    return;
                }
                if (cameraDevice == null && !opening && !finished) {
                    openCamera();
                }
            }

            @Override
            public void surfaceDestroyed(@NonNull SurfaceHolder holder) {
                closeCamera();
            }
        });

        Button back = view.findViewById(R.id.button_camera_back);
        back.setText(s("Back"));
        back.setOnClickListener(v -> finish());

        shutter = view.findViewById(R.id.button_camera_click);
        shutter.setText(s("Click"));
        pictureRequested = false;
        shutter.setOnClickListener(v -> {
            // A photo can only be asked for once: the phone spends the better part of a
            // second focusing and showing nothing for it, which invites a second tap. And
            // not before the preview runs - there is nothing to take one from.
            if (pictureRequested || session == null) {
                return;
            }
            pictureRequested = true;
            v.setEnabled(false);
            takePicture();
        });

        Button chooseFromGallery = view.findViewById(R.id.button_choose_from_gallery);
        chooseFromGallery.setText(s("Gallery"));
        chooseFromGallery.setOnClickListener(v -> {
            Intent intent = new Intent();
            intent.setType("image/*");
            intent.setAction(Intent.ACTION_GET_CONTENT);
            startActivityForResult(Intent.createChooser(intent, "Select Picture"), PICK_IMAGE);
        });

        return view;
    }

    @Override
    public void onDestroyView() {
        closeCamera();
        super.onDestroyView();
    }

    /**
     * Picks the camera and the sizes to run it at, without opening it. False when the phone
     * has no camera to offer or will not describe it.
     */
    private boolean prepareCamera() {
        FragmentActivity activity = getActivity();
        if (activity == null) {
            return false;
        }
        try {
            cameraManager = (CameraManager) activity.getSystemService(Context.CAMERA_SERVICE);
            if (cameraManager == null) {
                return false;
            }
            // The first rear camera listed is the phone's main one: on a phone with several
            // lenses it is the one that stands for all of them, and the ultra-wide and
            // telephoto ones, where listed at all, come after it. Failing a rear camera
            // (a tablet, a Chromebook), whichever there is.
            String chosen = null;
            CameraCharacteristics characteristics = null;
            for (String id : cameraManager.getCameraIdList()) {
                CameraCharacteristics c = cameraManager.getCameraCharacteristics(id);
                Integer facing = c.get(CameraCharacteristics.LENS_FACING);
                boolean rear = facing != null && facing == CameraMetadata.LENS_FACING_BACK;
                if (chosen == null || rear) {
                    chosen = id;
                    characteristics = c;
                }
                if (rear) {
                    break;
                }
            }
            if (chosen == null) {
                return false;
            }
            StreamConfigurationMap map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map == null) {
                return false;
            }
            // Of the photo sizes the biggest is not wanted. The photo is decoded whole and
            // handed to the GL side as one texture, so a 50 Mpx sensor would ask for a
            // 8160x6120 texture - 200 MB of pixels, above the largest texture a good many
            // phones will make at all. Nothing needs that: BackgroundPicManager draws the
            // picture scaled to the screen, and PhotoSkylineAligner reduces it to 480 px
            // wide before matching it.
            int[] picture = choosePictureSize(asPairs(map.getOutputSizes(ImageFormat.JPEG)), MAX_PICTURE_EDGE);
            if (picture == null) {
                return false;
            }
            int[] preview = choosePreviewSize(asPairs(map.getOutputSizes(SurfaceHolder.class)), picture);
            if (preview == null) {
                return false;
            }
            Integer orientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION);
            Integer facing = characteristics.get(CameraCharacteristics.LENS_FACING);
            cameraId = chosen;
            pictureSize = picture;
            previewSize = preview;
            sensorOrientation = orientation == null ? 90 : orientation;
            frontFacing = facing != null && facing == CameraMetadata.LENS_FACING_FRONT;
            focusMode = chooseFocusMode(characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES));
            return true;
        } catch (CameraAccessException | RuntimeException e) {
            // The camera service can be down, or the camera switched off by the device's
            // policy; either way there is no viewfinder to show.
            e.printStackTrace();
            return false;
        }
    }

    private static int[][] asPairs(Size[] sizes) {
        if (sizes == null) {
            return new int[0][];
        }
        int[][] pairs = new int[sizes.length][];
        for (int i = 0; i < sizes.length; i++) {
            pairs[i] = new int[] {sizes[i].getWidth(), sizes[i].getHeight()};
        }
        return pairs;
    }

    private int displayDegrees() {
        FragmentActivity activity = getActivity();
        if (activity == null) {
            return 0;
        }
        switch (activity.getWindowManager().getDefaultDisplay().getRotation()) {
            case Surface.ROTATION_90:
                return 90;
            case Surface.ROTATION_180:
                return 180;
            case Surface.ROTATION_270:
                return 270;
            default:
                return 0;
        }
    }

    /** Sizes the viewfinder to the preview's shape, as large as its box allows. */
    private void fitViewfinder() {
        if (surfaceView == null || previewSize == null) {
            return;
        }
        View box = (View) surfaceView.getParent();
        if (box == null || box.getWidth() <= 0 || box.getHeight() <= 0) {
            return;
        }
        // The sensor's picture is wider than tall; held upright, the phone shows it turned.
        boolean turned = uprightRotation(sensorOrientation, displayDegrees(), frontFacing) % 180 != 0;
        int[] fitted = fitInside(box.getWidth(), box.getHeight(),
                turned ? previewSize[1] : previewSize[0], turned ? previewSize[0] : previewSize[1]);
        ViewGroup.LayoutParams params = surfaceView.getLayoutParams();
        if (params.width != fitted[0] || params.height != fitted[1]) {
            params.width = fitted[0];
            params.height = fitted[1];
            surfaceView.setLayoutParams(params);
        }
    }

    private void openCamera() {
        FragmentActivity activity = getActivity();
        if (activity == null || ActivityCompat.checkSelfPermission(activity, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            cameraUnavailable();
            return;
        }
        opening = true;
        final CameraDevice.StateCallback callback = new CameraDevice.StateCallback() {
            @Override
            public void onOpened(@NonNull CameraDevice device) {
                opening = false;
                if (finished || surfaceView == null || !surfaceView.getHolder().getSurface().isValid()) {
                    // Left while the camera was still opening.
                    closeInBackground(null, device, null);
                    return;
                }
                cameraDevice = device;
                startSession();
            }

            @Override
            public void onDisconnected(@NonNull CameraDevice device) {
                // Taken by another app, or by the phone's own camera coming forward.
                lost(device);
            }

            @Override
            public void onError(@NonNull CameraDevice device, int error) {
                lost(device);
            }

            private void lost(CameraDevice device) {
                opening = false;
                if (cameraDevice == device) {
                    closeCamera();
                } else {
                    closeInBackground(null, device, null);
                }
                cameraUnavailable();
            }
        };
        final CameraManager manager = cameraManager;
        final String id = cameraId;
        CAMERA_IO.execute(() -> {
            try {
                manager.openCamera(id, callback, handler);
            } catch (CameraAccessException | RuntimeException e) {
                // Held by another app (a video call in a window), switched off by the device's
                // policy, or the permission withdrawn while the screen was up.
                e.printStackTrace();
                handler.post(() -> {
                    opening = false;
                    cameraUnavailable();
                });
            }
        });
    }

    private void startSession() {
        try {
            imageReader = ImageReader.newInstance(pictureSize[0], pictureSize[1], ImageFormat.JPEG, 2);
            imageReader.setOnImageAvailableListener(this::onPhoto, handler);
            final CameraDevice device = cameraDevice;
            device.createCaptureSession(
                    Arrays.asList(surfaceView.getHolder().getSurface(), imageReader.getSurface()),
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(@NonNull CameraCaptureSession configured) {
                            if (cameraDevice != device) {
                                return;
                            }
                            session = configured;
                            startPreview();
                        }

                        @Override
                        public void onConfigureFailed(@NonNull CameraCaptureSession failed) {
                            if (cameraDevice == device) {
                                cameraUnavailable();
                            }
                        }
                    }, handler);
        } catch (CameraAccessException | RuntimeException e) {
            e.printStackTrace();
            cameraUnavailable();
        }
    }

    private CaptureRequest.Builder previewRequest() throws CameraAccessException {
        CaptureRequest.Builder builder = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
        builder.addTarget(surfaceView.getHolder().getSurface());
        builder.set(CaptureRequest.CONTROL_AF_MODE, focusMode);
        return builder;
    }

    private void startPreview() {
        try {
            session.setRepeatingRequest(previewRequest().build(), focusWatcher, handler);
        } catch (CameraAccessException | RuntimeException e) {
            e.printStackTrace();
            cameraUnavailable();
        }
    }

    /** Watches the preview's frames for the lens settling, once the shutter has asked. */
    private final CameraCaptureSession.CaptureCallback focusWatcher = new CameraCaptureSession.CaptureCallback() {
        @Override
        public void onCaptureCompleted(@NonNull CameraCaptureSession s, @NonNull CaptureRequest request, @NonNull TotalCaptureResult result) {
            if (!awaitingFocus) {
                return;
            }
            Integer state = result.get(CaptureResult.CONTROL_AF_STATE);
            // Locked sharp, or locked having given up: either way it will get no better.
            // A camera that does not report the state at all is not waited for.
            if (state == null
                    || state == CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED
                    || state == CameraMetadata.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED) {
                captureStill();
            }
        }
    };

    private final Runnable focusTimeout = this::captureStill;

    /**
     * The shutter. With a lens that focuses, the focus is locked first - continuous focus may
     * be in the middle of a sweep at the moment of the tap - and the photo follows when the
     * lens reports back, or after FOCUS_TIMEOUT_MS if it never does.
     */
    private void takePicture() {
        if (focusMode == CameraMetadata.CONTROL_AF_MODE_OFF) {
            captureStill();
            return;
        }
        try {
            CaptureRequest.Builder builder = previewRequest();
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START);
            awaitingFocus = true;
            handler.postDelayed(focusTimeout, FOCUS_TIMEOUT_MS);
            session.capture(builder.build(), focusWatcher, handler);
        } catch (CameraAccessException | RuntimeException e) {
            e.printStackTrace();
            captureStill();
        }
    }

    private void captureStill() {
        awaitingFocus = false;
        handler.removeCallbacks(focusTimeout);
        if (stillRequested || session == null || cameraDevice == null) {
            return;
        }
        stillRequested = true;
        try {
            CaptureRequest.Builder builder = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            builder.addTarget(imageReader.getSurface());
            builder.set(CaptureRequest.CONTROL_AF_MODE, focusMode);
            // The camera either turns the pixels or writes the turn into the Exif block;
            // setBytesAsBackgroundImage honours the tag, as it does for a gallery photo.
            builder.set(CaptureRequest.JPEG_ORIENTATION, uprightRotation(sensorOrientation, displayDegrees(), frontFacing));
            builder.set(CaptureRequest.JPEG_QUALITY, (byte) 90);
            session.capture(builder.build(), new CameraCaptureSession.CaptureCallback() {
                @Override
                public void onCaptureFailed(@NonNull CameraCaptureSession s, @NonNull CaptureRequest request, @NonNull CaptureFailure failure) {
                    cameraUnavailable();
                }
            }, handler);
        } catch (CameraAccessException | RuntimeException e) {
            // Whatever the camera's reason, it is not worth the app for: this runs on the UI
            // thread, where an exception goes straight to the global handler and takes the
            // process with it. Back to the map instead, where everything else still works
            // and the picture can be picked from the gallery.
            e.printStackTrace();
            cameraUnavailable();
        }
    }

    /** The photo has arrived, as a JPEG. */
    private void onPhoto(ImageReader reader) {
        if (reader != imageReader) {
            // The screen was taken down and the reader handed to CAMERA_IO to close.
            return;
        }
        final byte[] data;
        try (Image image = reader.acquireNextImage()) {
            if (image == null) {
                return;
            }
            ByteBuffer buffer = image.getPlanes()[0].getBuffer();
            data = new byte[buffer.remaining()];
            buffer.get(data);
        } catch (RuntimeException e) {
            e.printStackTrace();
            cameraUnavailable();
            return;
        }
        // Back to the map at once, with its "Loading..." screen up while the picture is
        // decoded and turned upright on a worker. The bytes go as the camera wrote them,
        // Exif block included: the focal length in it gives the skyline match its field of
        // view. (They used to be decoded, turned and encoded again here, which dropped it.)
        if (getC() != null && getC().getMapViewerScreen() != null) {
            getC().getMapViewerScreen().setPhotoLoading(true);
        }
        finish();
        getC().submitExecutorGeneric(() -> {
            try {
                setBytesAsBackgroundImage(data);
                com.peaknav.viewer.PhotoSkylineAligner.photoTakenHere();
            } catch (RuntimeException e) {
                e.printStackTrace();
                if (getC() != null && getC().getMapViewerScreen() != null) {
                    getC().getMapViewerScreen().setPhotoLoading(false);
                }
            }
        });
    }

    private void closeCamera() {
        awaitingFocus = false;
        handler.removeCallbacksAndMessages(null);
        CameraCaptureSession closingSession = session;
        CameraDevice closingDevice = cameraDevice;
        ImageReader closingReader = imageReader;
        session = null;
        cameraDevice = null;
        imageReader = null;
        closeInBackground(closingSession, closingDevice, closingReader);
    }

    /**
     * Closes on {@link #CAMERA_IO}, in the order the camera needs: the session, then the device,
     * then the reader whose surface they were writing to. Any of them may be null.
     */
    private static void closeInBackground(final CameraCaptureSession closingSession,
                                          final CameraDevice closingDevice,
                                          final ImageReader closingReader) {
        if (closingSession == null && closingDevice == null && closingReader == null) {
            return;
        }
        CAMERA_IO.execute(() -> {
            if (closingSession != null) {
                try {
                    closingSession.close();
                } catch (RuntimeException ignored) {
                    // already gone with its camera
                }
            }
            if (closingDevice != null) {
                try {
                    closingDevice.close();
                } catch (RuntimeException ignored) {
                    // already gone
                }
            }
            if (closingReader != null) {
                closingReader.close();
            }
        });
    }

    /** No camera, or not any more: said, and back to the map. */
    private void cameraUnavailable() {
        if (finished) {
            return;
        }
        closeCamera();
        if (getActivity() != null) {
            android.widget.Toast.makeText(getActivity(),
                    com.peaknav.utils.PeakNavUtils.s("Camera_unavailable"),
                    android.widget.Toast.LENGTH_LONG).show();
        }
        finish();
    }

    private void finish() {
        if (finished) {
            return;
        }
        finished = true;
        ((NativeScreenCallerAndroid) getNativeScreenCaller()).popStack();
    }
}
