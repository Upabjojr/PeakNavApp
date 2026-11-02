package com.peaknav.views;

import static com.peaknav.compatibility.NativeScreenCallerAndroid.showCameraSettingsDialog;
import static com.peaknav.utils.PeakNavPermissions.LOCATION_REQUEST_CODE;
import static com.peaknav.utils.PeakNavPermissions.handleLocationPermission;
import static com.peaknav.utils.PeakNavUtils.getC;
import static com.peaknav.utils.PeakNavUtils.getLoadFactory;
import static com.peaknav.utils.PeakNavUtils.getNativeScreenCaller;
import static com.peaknav.utils.PeakNavUtils.looksLikeImage;
import static com.peaknav.utils.PeakNavUtils.checkImageGpsAndPrompt;
import static com.peaknav.utils.PeakNavUtils.setBytesAsBackgroundImage;
import static com.peaknav.viewer.controller.MapController.setNumOfCpuCores;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.widget.FrameLayout;

import androidx.annotation.Nullable;
import androidx.core.app.ActivityCompat;
import androidx.fragment.app.FragmentActivity;
import androidx.fragment.app.FragmentTransaction;

import com.badlogic.gdx.backends.android.AndroidFragmentApplication;
import com.badlogic.gdx.maps.MapLayers;
import com.peaknav.R;
import com.peaknav.utils.AndroidUI;
import com.peaknav.singleton.MapViewerAndroidSingleton;
import com.peaknav.utils.StopThreadException;
import com.peaknav.viewer.MapApp;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.LinkedList;
import java.util.Queue;


public class AndroidLauncher extends FragmentActivity implements AndroidFragmentApplication.Callbacks {

	public static final int PICK_IMAGE = 324;
	public static final int PICK_GPX = 325;
	public Queue<Runnable> locationPermissionCallbacks = new LinkedList();
	// This variable CANNOT be static, otherwise Android will not deserialize
	// the graphics contents correctly:
	private MapApp mapApp;

	public static final String[] CAMERA_PERMISSION = new String[]{Manifest.permission.CAMERA};
	public static final int CAMERA_REQUEST_CODE = 10;
	public static final int MEDIA_LOCATION_REQUEST_CODE = 41;
	public static final int NOTIFICATIONS_REQUEST_CODE = 42;

	@Override
	public void onRequestPermissionsResult(int requestCode, String permissions[], int[] grantResults) {
		super.onRequestPermissionsResult(requestCode, permissions, grantResults);

		if (requestCode == CAMERA_REQUEST_CODE) {
			if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
				getNativeScreenCaller().openCameraPictureView();
			} else {
				if (ActivityCompat.checkSelfPermission(
						this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_DENIED &&
					!ActivityCompat.shouldShowRequestPermissionRationale(
							this, Manifest.permission.CAMERA)) {
					showCameraSettingsDialog(this);
				} else {
					// A plain "Deny": the next tap on the camera asks again, but say why nothing
					// opened this time rather than leaving the tap without an answer.
					android.widget.Toast.makeText(this,
							com.peaknav.utils.PeakNavUtils.s("Camera_permission_needed_to_take_pictures"),
							android.widget.Toast.LENGTH_LONG).show();
				}
			}
		} else if (requestCode == LOCATION_REQUEST_CODE) {
			com.peaknav.compatibility.NativeScreenCallerAndroid nsc =
					(com.peaknav.compatibility.NativeScreenCallerAndroid) getNativeScreenCaller();
			handleLocationPermission(this, () -> {
				if (nsc != null) {
					nsc.locationPermissionAnswered(true);
				}
				while (!locationPermissionCallbacks.isEmpty()) {
					Runnable runnable = locationPermissionCallbacks.poll();
					runnable.run();
				}
			}, () -> nsc != null && nsc.locationPermissionAnswered(false));
		} else if (requestCode == MEDIA_LOCATION_REQUEST_CODE) {
			// Open the picker whether or not media-location access was granted. If it was
			// denied, the import will simply warn that the image location cannot be read.
			com.peaknav.compatibility.NativeScreenCallerAndroid nsc =
					(com.peaknav.compatibility.NativeScreenCallerAndroid) getNativeScreenCaller();
			if (nsc != null) {
				nsc.launchGalleryPicker();
			}
		} else if (requestCode == NOTIFICATIONS_REQUEST_CODE) {
			// What the service posted before the answer was dropped: post it again.
			if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
				com.peaknav.compatibility.MapDataDownloadService.showAgain();
			}
		}
	}

	@Override
	protected void onCreate(Bundle savedInstanceState) {
		// The system Back button, made to do what the on-screen Back button does.
		//
		// Leaving one of these screens is four steps, not one: hide the overlay the
		// fragment sits in, show the map again, pop the fragment, and resume the renderer
		// (NativeScreenCallerAndroid.popStack). Plain Back does only the third, so the
		// fragment vanished while the overlay stayed in front of a still-hidden,
		// still-paused map - a blank screen with the app apparently dead behind it.
		//
		// Registered on the dispatcher rather than by overriding onBackPressed, because
		// this app targets SDK 36: from Android 16 predictive back is on by default and
		// onBackPressed is NEVER CALLED, so an override there is dead code that looks
		// exactly like a working fix. The dispatcher is the supported route and works on
		// every version.
		getOnBackPressedDispatcher().addCallback(this,
				new androidx.activity.OnBackPressedCallback(true) {
			@Override
			public void handleOnBackPressed() {
				// The search and download screens are drawn by libGDX, not fragments: with
				// nothing on the back stack, Back would have left the app from inside them.
				if (com.peaknav.viewer.mapscreens.MapScreens.isOpen()) {
					com.peaknav.viewer.mapscreens.MapScreens.back();
					return;
				}
				// Nor is the tutorial: Back closes it and shows the map again, as its own
				// close button and the desktop's Escape do, rather than leaving the app.
				com.peaknav.viewer.MapApp app = com.peaknav.viewer.MapViewerSingleton.getAppInstance();
				if (app != null && app.mapViewerScreen != null && app.mapViewerScreen.tutorialOverlay != null
						&& app.mapViewerScreen.tutorialOverlay.isVisible()) {
					// On the render thread, which the stage belongs to.
					com.badlogic.gdx.Gdx.app.postRunnable(() -> app.mapViewerScreen.tutorialOverlay.hide());
					return;
				}
				// Nor is the slideshow, which hides the menu it was opened from: with no menu
				// on show, Back fell through to the end and left the app.
				if (app != null && app.mapViewerScreen != null && app.mapViewerScreen.slideShowOverlay != null
						&& app.mapViewerScreen.slideShowOverlay.isVisible()) {
					com.badlogic.gdx.Gdx.app.postRunnable(() -> app.mapViewerScreen.slideShowOverlay.hide());
					return;
				}
				// Nor are the options menu and its submenus: Back does what their own Back
				// button does - a submenu back to its menu, the menu closed - instead of
				// leaving the app.
				if (app != null && app.mapViewerScreen != null && app.mapViewerScreen.optionPane != null
						&& app.mapViewerScreen.optionPane.isAnyMenuVisible()) {
					com.badlogic.gdx.Gdx.app.postRunnable(() -> app.mapViewerScreen.optionPane.pressBack());
					return;
				}
				if (getSupportFragmentManager().getBackStackEntryCount() > 0) {
					com.peaknav.compatibility.NativeScreenCaller caller =
							com.peaknav.utils.PeakNavUtils.getNativeScreenCaller();
					if (caller instanceof com.peaknav.compatibility.NativeScreenCallerAndroid) {
						((com.peaknav.compatibility.NativeScreenCallerAndroid) caller).popStack();
						return;
					}
				}
				// Nothing of ours to close: hand the press back to the system, which
				// leaves the app. Disabling first stops this callback catching it again.
				setEnabled(false);
				getOnBackPressedDispatcher().onBackPressed();
				setEnabled(true);
			}
		});

		// Nothing is restored, deliberately: a relaunch after the process was killed starts
		// from the map, as a first launch does.
		//
		// Given the saved state, FragmentActivity rebuilds every fragment that was open by
		// calling its no-argument constructor - and the download chooser and the "go to
		// download" dialog have none, since they are made with the area they are about. So
		// an app killed in the background with one of them open (the first-run wizard, left
		// for Settings to allow location, is exactly where Android does that) threw
		// Fragment.InstantiationException on every relaunch, reported from the field on
		// 1.3.1. A constructor alone would not have helped: whatever came back would be empty,
		// and so would the rest - this method builds MapApp and its main fragment afresh on
		// every call and replaces whatever sits in the map container, and the other screens
		// lean on that state. Passing null drops the saved fragments before anything reads
		// them.
		super.onCreate(null);

		// 20 frames a second while nothing on the map is happening, to save battery; see
		// IdleFrameRate. libGDX ignores setForegroundFPS on Android, hence the pacer.
		com.peaknav.viewer.screens.IdleFrameRate.setPacer(new AndroidIdlePacer(this));
		com.peaknav.viewer.screens.IdleFrameRate.setEnabled(true);

		// Labels in scripts the app's fonts lack - a place's own name, for a reader of that
		// script - are drawn by Android's text; see LabelTextRasterizer.
		com.peaknav.viewer.labels.LabelTextRasterizers.set(new AndroidLabelRasterizer());

		setContentView(R.layout.activity_main);

		// The previous handler silently System.exit(1)'d on ANY uncaught exception on ANY thread,
		// without logging: a transient worker-thread failure during startup closed the app
		// immediately with no trace. Now every crash is written to a log file, main/GL-thread
		// crashes are handed to the platform's own handler (proper crash dialog + system report),
		// and a background worker's exception only kills that worker, not the whole app.
		final Thread.UncaughtExceptionHandler previousHandler =
				Thread.getDefaultUncaughtExceptionHandler();
		Thread.setDefaultUncaughtExceptionHandler((thread, e) -> {
			if (e instanceof StopThreadException) {
				return;
			}
			e.printStackTrace();
			try {
				if (getLoadFactory() != null) {
					getLoadFactory().getCrashLogger(e, "crash").logToFile();
				}
			} catch (Throwable ignored) {
				// Logging must never turn a survivable crash into a fatal one.
			}
			boolean fatalThread = thread == Looper.getMainLooper().getThread()
					|| thread.getName().startsWith("GLThread");
			if (fatalThread) {
				if (previousHandler != null) {
					previousHandler.uncaughtException(thread, e);
				} else {
					System.exit(1);
				}
			}
		});

		setNumOfCpuCores(Runtime.getRuntime().availableProcessors());

		AndroidUI.setInstance(this);

		MapViewerAndroidSingleton.initializeAndroidLoadFactory(getApplicationContext(),this);
		mapApp = new MapApp(MapViewerAndroidSingleton.getLoadFactory());
		// A frame for each step of the start-up, not all of it in one: see setStartUpInSteps.
		mapApp.setStartUpInSteps(true);
		MapViewerAndroidSingleton.setAppInstance(mapApp);

		MapViewerAndroidSingleton.getAppInstance();

		setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR);

		FrameLayout mapContainer = findViewById(R.id.map_container);

		AndroidMainFragment fragment = new AndroidMainFragment(mapApp);

		/*
		AndroidApplicationConfiguration config = new AndroidApplicationConfiguration();
		config.useAccelerometer = true;
		config.useCompass = true;

		mapContainer.addView(fragment.initializeForView(mapApp, config));
		 */

		FragmentTransaction trans = getSupportFragmentManager().beginTransaction();
		trans.replace(R.id.map_container, fragment);
		trans.commit();

		// A photo or GPX may have launched us via the share sheet.
		// Not an intent the app is being relaunched with from Recents: that is the one it was
		// first started with, and its share or geo: link was applied again at every relaunch.
		Intent launch = getIntent();
		if (launch != null && (launch.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0
				&& savedInstanceState == null) {
			handleIncomingShare(launch);
		}
	}

	@Override
	protected void onNewIntent(Intent intent) {
		super.onNewIntent(intent);
		// singleTask: a share that arrives while we're already running comes in here.
		setIntent(intent);
		handleIncomingShare(intent);
	}

	private final Handler shareHandler = new Handler(Looper.getMainLooper());
	private byte[] pendingShareData;
	private boolean pendingShareIsGpx;

	/**
	 * Handle an ACTION_SEND / ACTION_VIEW of an image or GPX. The content is read straight away
	 * (the sender may revoke the URI grant soon), then applied once the map is up.
	 */
	private void handleIncomingShare(Intent intent) {
		if (intent == null) {
			return;
		}
		String action = intent.getAction();
		Uri uri = null;
		if (Intent.ACTION_SEND.equals(action)) {
			uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
		} else if (Intent.ACTION_VIEW.equals(action)) {
			uri = intent.getData();
		}
		if (uri == null) {
			return;
		}
		// A coordinate handed to us by another app: nothing to read, just a place to go.
		if ("geo".equalsIgnoreCase(uri.getScheme())) {
			double[] point = com.peaknav.utils.CoordinateLinks.parseGeoUri(uri.toString());
			if (point != null) {
				pendingGeoLat = point[0];
				pendingGeoLon = point[1];
				processPendingGeo(0);
			}
			return;
		}
		// Read on a thread of its own, not here on the main thread: a file in Drive or a mail
		// attachment is fetched over the network as it is read, and a large one held the app
		// unresponsive, or ran it out of memory. The read starts now, while the grant holds.
		final Uri shared = uri;
		Thread reader = new Thread(() -> {
			String problem = null;
			byte[] data = null;
			boolean gpx = false;
			try {
				data = readShareBytes(shared);
				if (data != null && data.length > 0) {
					// Decided by the bytes: a picture Android can decode is a picture, text that
					// starts like XML is a track, anything else is neither. Everything that was
					// not a JPEG or a PNG used to be taken for a track.
					byte[] image = com.peaknav.utils.ImportedFiles.asReadableImage(this, data);
					if (image != null) {
						data = image;
					} else if (com.peaknav.utils.ImportedFiles.looksLikeXml(data)) {
						gpx = true;
					} else {
						problem = "Share_unreadable";
					}
				}
			} catch (com.peaknav.utils.ImportedFiles.TooLarge tooLarge) {
				problem = "Share_too_large";
			}
			final byte[] read = data;
			final boolean isGpx = gpx;
			final String message = problem;
			shareHandler.post(() -> {
				if (message != null) {
					android.widget.Toast.makeText(this, com.peaknav.utils.PeakNavUtils.s(message), android.widget.Toast.LENGTH_LONG).show();
					return;
				}
				if (read == null || read.length == 0) {
					return;
				}
				pendingShareData = read;
				pendingShareIsGpx = isGpx;
				processPendingShare(0);
			});
		}, "share-reader");
		reader.setDaemon(true);
		reader.start();
	}

	/** Applies the pending share once the map controller and its screen exist, retrying briefly. */
	private void processPendingShare(final int attempt) {
		if (pendingShareData == null) {
			return;
		}
		if (!mapReady()) {
			if (attempt < 120) {
				shareHandler.postDelayed(() -> processPendingShare(attempt + 1), 250);
			} else {
				// Given up on: said, and the bytes let go. They were kept, and nothing said.
				pendingShareData = null;
				android.widget.Toast.makeText(this, com.peaknav.utils.PeakNavUtils.s("Share_not_ready"),
						android.widget.Toast.LENGTH_LONG).show();
			}
			return;
		}
		byte[] data = pendingShareData;
		boolean isGpx = pendingShareIsGpx;
		pendingShareData = null;
		if (isGpx) {
			// On the render thread, as the other platforms do: it toasts and moves the camera.
			final String xml = new String(data, java.nio.charset.StandardCharsets.UTF_8);
			com.badlogic.gdx.Gdx.app.postRunnable(() -> {
				try {
					getC().gpxManager.loadFromXml(xml);
				} catch (Exception e) {
					e.printStackTrace();
				}
			});
			return;
		}
		// Decoded on a worker with the "Loading..." screen up, as a picked photo is.
		setPhotoLoading(true);
		getC().submitExecutorGeneric(() -> {
			try {
				setBytesAsBackgroundImage(data);
				checkImageGpsAndPrompt(data);
			} catch (Exception e) {
				e.printStackTrace();
				setPhotoLoading(false);
			}
		});
	}

	/**
	 * Whether a share can be applied: this activity's app has been created by libGDX. The map
	 * screen alone was the old test, and it exists from MapApp's constructor on - so a photo
	 * shared into a PeakNav that was not running was applied in onCreate, before libGDX had
	 * started, and crashed the app on the missing Gdx.app. Up to half a minute is waited.
	 */
	private boolean mapReady() {
		return mapApp != null && mapApp.isCreated() && com.badlogic.gdx.Gdx.app != null
				&& getC() != null && getC().getMapViewerScreen() != null;
	}

	/** The map's "Loading..." screen while a photo is read and decoded; safe from any thread. */
	private static void setPhotoLoading(boolean loading) {
		if (getC() != null && getC().getMapViewerScreen() != null) {
			getC().getMapViewerScreen().setPhotoLoading(loading);
		}
	}

	private Double pendingGeoLat;
	private Double pendingGeoLon;

	/** Flies to a coordinate handed in by another app, once the map exists. */
	private void processPendingGeo(final int attempt) {
		if (pendingGeoLat == null || pendingGeoLon == null) {
			return;
		}
		if (!mapReady()) {
			if (attempt < 120) {
				shareHandler.postDelayed(() -> processPendingGeo(attempt + 1), 250);
			} else {
				pendingGeoLat = null;
				pendingGeoLon = null;
				android.widget.Toast.makeText(this, com.peaknav.utils.PeakNavUtils.s("Share_not_ready"),
						android.widget.Toast.LENGTH_LONG).show();
			}
			return;
		}
		double lat = pendingGeoLat;
		double lon = pendingGeoLon;
		pendingGeoLat = null;
		pendingGeoLon = null;
		// Ask about missing data for this area, as a tap on the map would: arriving from
		// another app is exactly when the region is likely to be one never visited. On the
		// render thread, which core's state belongs to.
		com.badlogic.gdx.Gdx.app.postRunnable(() -> {
			try {
				getC().L.setCurrentTargetCoords(lat, lon);
			} catch (Exception e) {
				e.printStackTrace();
			}
		});
	}

	/** Every byte of a picked picture, or null if the provider has no stream for it. */
	private byte[] readPickedBytes(Uri uri) throws java.io.IOException {
		return com.peaknav.utils.ImportedFiles.read(getContentResolver(), uri);
	}

	private byte[] readShareBytes(Uri uri) throws com.peaknav.utils.ImportedFiles.TooLarge {
		Uri readUri = uri;
		// On Android 10+ ask for the un-redacted original so an image's GPS EXIF survives; harmless
		// (and reversible) if the URI isn't a MediaStore item.
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && "content".equals(uri.getScheme())) {
			try {
				readUri = MediaStore.setRequireOriginal(uri);
			} catch (Exception ignored) {
				readUri = uri;
			}
		}
		byte[] bytes = readAllBytes(readUri);
		if (bytes == null && readUri != uri) {
			bytes = readAllBytes(uri); // fall back to the plain URI
		}
		return bytes;
	}

	private byte[] readAllBytes(Uri uri) throws com.peaknav.utils.ImportedFiles.TooLarge {
		try {
			return com.peaknav.utils.ImportedFiles.read(getContentResolver(), uri);
		} catch (com.peaknav.utils.ImportedFiles.TooLarge tooLarge) {
			throw tooLarge;
		} catch (Exception e) {
			return null;
		}
	}

	@Override
	protected void onPause() {
		// No position searched for while the app is not in front (#118).
		if (getNativeScreenCaller() instanceof com.peaknav.compatibility.NativeScreenCallerAndroid) {
			((com.peaknav.compatibility.NativeScreenCallerAndroid) getNativeScreenCaller()).cancelLocationRequestOnPause();
		}
		super.onPause();
	}

	@Override
	protected void onDestroy() {
		super.onDestroy();
	}

	@Override
	protected void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
		super.onActivityResult(requestCode, resultCode, data);

		if (requestCode == PICK_IMAGE && resultCode == RESULT_OK
				&& data != null && data.getData() != null) {

			// Android 10+ redacts the GPS EXIF from the stream it hands back. Ask for the
			// original bytes so the location survives; this needs ACCESS_MEDIA_LOCATION and
			// only works for MediaStore uris, so fall back to the plain uri otherwise.
			Uri imageUri = data.getData();
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
				try {
					imageUri = MediaStore.setRequireOriginal(imageUri);
				} catch (Exception ignored) {
					imageUri = data.getData();
				}
			}

			// Read and decoded on a worker, not here: this runs before the activity resumes,
			// so the render thread is still paused and would show nothing - not even the
			// "Loading..." screen - until the whole file had been read and decoded.
			final Uri pickedUri = imageUri;
			final Uri plainUri = data.getData();
			setPhotoLoading(true);
			getC().submitExecutorGeneric(() -> {
				// A deleted file, revoked permission, or corrupt image must fail
				// gracefully here rather than crash the app.
				try {
					byte[] b;
					try {
						b = readPickedBytes(pickedUri);
					} catch (Exception withoutPermission) {
						// The original bytes are refused without ACCESS_MEDIA_LOCATION, by an
						// exception from openInputStream. The photo was then not shown at all,
						// with nothing said. The plain uri gives it without its location,
						// which checkImageGpsAndPrompt then asks for.
						if (pickedUri.equals(plainUri)) {
							throw withoutPermission;
						}
						b = readPickedBytes(plainUri);
					}
					if (b == null) {
						setPhotoLoading(false);
						return;
					}
					byte[] readable = com.peaknav.utils.ImportedFiles.asReadableImage(this, b);
					if (readable == null) {
						setPhotoLoading(false);
						runOnUiThread(() -> android.widget.Toast.makeText(this, com.peaknav.utils.PeakNavUtils.s("Share_unreadable"),
								android.widget.Toast.LENGTH_LONG).show());
						return;
					}
					b = readable;

					setBytesAsBackgroundImage(b);
					checkImageGpsAndPrompt(b);
				} catch (Exception e) {
					e.printStackTrace();
					setPhotoLoading(false);
				}
			});
		}

		if (requestCode == PICK_GPX && resultCode == RESULT_OK
				&& data != null && data.getData() != null) {
			// Read on a worker and parsed on the render thread, as a shared track is: here on
			// the main thread a large file, or one fetched from Drive, held the app unresponsive.
			final Uri picked = data.getData();
			getC().submitExecutorGeneric(() -> {
				try {
					byte[] bytes = com.peaknav.utils.ImportedFiles.read(getContentResolver(), picked);
					if (bytes == null) {
						return;
					}
					final String xml = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
					com.badlogic.gdx.Gdx.app.postRunnable(() -> getC().gpxManager.loadFromXml(xml));
				} catch (com.peaknav.utils.ImportedFiles.TooLarge tooLarge) {
					runOnUiThread(() -> android.widget.Toast.makeText(this,
							com.peaknav.utils.PeakNavUtils.s("Share_too_large"), android.widget.Toast.LENGTH_LONG).show());
				} catch (Exception e) {
					e.printStackTrace();
				}
			});
		}
	}

	@Override
	public void exit() {

	}

	@Override
	public void onPointerCaptureChanged(boolean hasCapture) {
		super.onPointerCaptureChanged(hasCapture);
	}
}
