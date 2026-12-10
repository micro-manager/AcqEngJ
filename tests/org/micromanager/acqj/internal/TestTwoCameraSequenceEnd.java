package org.micromanager.acqj.internal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeoutException;
import mmcorej.TaggedImage;
import mmcorej.org.json.JSONObject;
import org.junit.Test;
import org.micromanager.acqj.api.AcquisitionAPI;
import org.micromanager.acqj.example.BlackHoleDataSink;
import org.micromanager.acqj.main.Acquisition;
import org.micromanager.acqj.main.AcquisitionEvent;

/**
 * A sequence acquired on two cameras: the engine must keep collecting images while either
 * camera is still running.
 *
 * <p>On real cameras the core camera's sequence can end while the other camera's last frame
 * is still on its way; the fake core below scripts that order.
 */
public class TestTwoCameraSequenceEnd {

   private static final String CORE_CAMERA = "Cam1";
   private static final String OTHER_CAMERA = "Cam2";
   private static final int SLICES = 2;
   private static final double TIMEOUT_MS = 100.0;

   private static final int LATE_FRAME_ARRIVES = 3;
   private static final int LATE_CAMERA_STOPS_EARLY = -1;
   private static final int LATE_FRAME_NEVER_ARRIVES = Integer.MAX_VALUE;

   private static final String TIME_LIMIT_LOG = "A camera was still running";

   private Engine engine_;
   private Acquisition acq_;

   @Test(timeout = 10000)
   public void lateFrameFromOtherCameraStillCollected() throws Exception {
      TwoCameraCore core = new TwoCameraCore(LATE_FRAME_ARRIVES);
      setUpEngine(core);

      acquireImages(volumeOnTwoCameras());

      assertEquals("every frame of both cameras should have been collected",
            2 * SLICES, core.framesPopped);
   }

   @Test(timeout = 10000)
   public void cameraStoppingEarlyEndsSequenceWithError() throws Exception {
      TwoCameraCore core = new TwoCameraCore(LATE_CAMERA_STOPS_EARLY);
      setUpEngine(core);

      AcquisitionEvent volume = volumeOnTwoCameras();
      HardwareControlException thrown = assertThrows(HardwareControlException.class,
            () -> acquireImages(volume));
      assertTrue("the error should say images did not arrive: " + thrown,
            String.valueOf(thrown.getMessage()).contains("Expected images did not arrive"));
      assertEquals("the frames that arrived should have been collected",
            2 * SLICES - 1, core.framesPopped);
   }

   /** The frames that arrived before the timeout are kept. */
   @Test(timeout = 10000)
   public void cameraMissingLastFrameTimesOutAndIsStopped() throws Exception {
      TwoCameraCore core = new TwoCameraCore(LATE_FRAME_NEVER_ARRIVES);
      setUpEngine(core);

      AcquisitionEvent volume = volumeOnTwoCameras(TIMEOUT_MS);
      assertThrows(TimeoutException.class, () -> acquireImages(volume));
      assertEquals("the frames that arrived should have been collected",
            2 * SLICES - 1, core.framesPopped);
      assertFalse("the other camera should have been stopped",
            core.isSequenceRunning(OTHER_CAMERA));
      assertFalse("the time limit should not end this wait: " + core.logged,
            core.loggedMentions(TIME_LIMIT_LOG));
   }

   /**
    * On a timeout every camera of the sequence is stopped. If one camera throws when asked whether
    * it is running or told to stop, the engine goes on to stop the cameras after it, and the
    * sequence ends with the timeout, not with that camera's error.
    */
   @Test(timeout = 10000)
   public void cameraThrowingDuringStopDoesNotKeepOthersRunning() throws Exception {
      TwoCameraCore core = new TwoCameraCore(LATE_FRAME_NEVER_ARRIVES);
      core.lastFrameMissingFrom(CORE_CAMERA);
      core.throwsOnRunningCheckOrStop(OTHER_CAMERA);
      setUpEngine(core);

      AcquisitionEvent volume = volumeOnTwoCameras(TIMEOUT_MS);
      assertThrows(TimeoutException.class, () -> acquireImages(volume));
      assertFalse("the core camera should have been stopped",
            core.isSequenceRunning(CORE_CAMERA));
      assertTrue("the failed stop should be in the core log: " + core.logged,
            core.loggedMentions("Error stopping sequence acquisition on " + OTHER_CAMERA));
      assertFalse("the time limit should not end this wait: " + core.logged,
            core.loggedMentions(TIME_LIMIT_LOG));
   }

   /**
    * A camera whose stop is refused while it keeps reporting running: only the cameras whose
    * stop went through are waited for, so the sequence still ends with the timeout.
    */
   @Test(timeout = 10000)
   public void cameraWithRefusedStopNotWaitedFor() throws Exception {
      TwoCameraCore core = new TwoCameraCore(LATE_FRAME_NEVER_ARRIVES);
      core.stopRefused(OTHER_CAMERA);
      setUpEngine(core);

      AcquisitionEvent volume = volumeOnTwoCameras(TIMEOUT_MS);
      assertThrows(TimeoutException.class, () -> acquireImages(volume));
      assertTrue("the refused stop should be in the core log: " + core.logged,
            core.loggedMentions("Error stopping sequence acquisition on " + OTHER_CAMERA));
      assertFalse("the time limit should not end this wait: " + core.logged,
            core.loggedMentions(TIME_LIMIT_LOG));
   }

   /** The camera's stop returns, but it keeps reporting running. */
   @Test(timeout = 10000)
   public void abortEndsWaitForCameraThatNeverStops() throws Exception {
      TwoCameraCore core = new TwoCameraCore(LATE_FRAME_NEVER_ARRIVES);
      core.stopIgnored(OTHER_CAMERA);
      setUpEngine(core);
      // the abort comes once the engine has told the camera to stop, so it lands in the wait
      Thread abort = new Thread(() -> {
         try {
            core.stopAsked.await();
         } catch (InterruptedException e) {
            return;
         }
         acq_.abort();
      });
      abort.start();

      AcquisitionEvent volume = volumeOnTwoCameras(TIMEOUT_MS);
      assertThrows(TimeoutException.class, () -> acquireImages(volume));
      assertTrue("the acquisition should be aborted", acq_.isAbortRequested());
      assertFalse("the abort should end this wait, not the time limit: " + core.logged,
            core.loggedMentions(TIME_LIMIT_LOG));
   }

   /** No timeout is set, so the engine waits for the late frame until the abort. */
   @Test(timeout = 10000)
   public void abortStopsCameraThatIsStillRunning() throws Exception {
      TwoCameraCore core = new TwoCameraCore(LATE_FRAME_NEVER_ARRIVES);
      setUpEngine(core);
      Thread abort = new Thread(() -> {
         try {
            core.firstEmptyPop.await();
         } catch (InterruptedException e) {
            return;
         }
         acq_.abort();
      });
      abort.start();

      acquireImages(volumeOnTwoCameras());
      assertTrue("the acquisition should be aborted", acq_.isAbortRequested());
      assertFalse("the other camera should have been stopped",
            core.isSequenceRunning(OTHER_CAMERA));
   }

   @Test(timeout = 10000)
   public void timeLimitEndsWaitForCameraThatNeverStops() throws Exception {
      TwoCameraCore core = new TwoCameraCore(LATE_FRAME_NEVER_ARRIVES);
      core.stopIgnored(OTHER_CAMERA);
      setUpEngine(core);

      AcquisitionEvent volume = volumeOnTwoCameras(TIMEOUT_MS);
      assertThrows(TimeoutException.class, () -> acquireImages(volume));
      assertFalse("the acquisition should not be aborted", acq_.isAbortRequested());
      assertTrue("the time limit should be in the core log: " + core.logged,
            core.loggedMentions(TIME_LIMIT_LOG));
   }

   @Test(timeout = 10000)
   public void slowStoppingCameraWaitedFor() throws Exception {
      TwoCameraCore core = new TwoCameraCore(LATE_FRAME_NEVER_ARRIVES);
      core.stopsAfterPolls(OTHER_CAMERA, 5);
      setUpEngine(core);

      AcquisitionEvent volume = volumeOnTwoCameras(TIMEOUT_MS);
      assertThrows(TimeoutException.class, () -> acquireImages(volume));
      assertEquals("the engine should wait until the stopped camera reports that it stopped",
            0, core.pollsUntilStopped);
      assertFalse("the time limit should not end this wait: " + core.logged,
            core.loggedMentions(TIME_LIMIT_LOG));
   }

   /**
    * A camera that throws when it is asked whether it is running (a label that is not an
    * initialized camera) is treated as not running: without a timeout the sequence ends with the
    * error for images that did not arrive.
    */
   @Test(timeout = 10000)
   public void cameraThrowingOnRunningCheckNotWaitedFor() throws Exception {
      TwoCameraCore core = new TwoCameraCore(LATE_FRAME_NEVER_ARRIVES);
      core.throwsOnRunningCheckOrStop(OTHER_CAMERA);
      setUpEngine(core);

      AcquisitionEvent volume = volumeOnTwoCameras();
      HardwareControlException thrown = assertThrows(HardwareControlException.class,
            () -> acquireImages(volume));
      assertTrue("the error should say images did not arrive: " + thrown,
            String.valueOf(thrown.getMessage()).contains("Expected images did not arrive"));
      assertTrue("the failed check should be in the core log: " + core.logged,
            core.loggedMentions("Error checking whether " + OTHER_CAMERA));
   }

   private void setUpEngine(TwoCameraCore core) throws Exception {
      EngineTestHarness.resetEngineSingleton();
      engine_ = new Engine(core);
      // initialize=false avoids makeSummaryMD(), which needs the native core.
      acq_ = new Acquisition(new BlackHoleDataSink(), false);
   }

   private void acquireImages(AcquisitionEvent volume) throws Exception {
      engine_.acquireImages(volume, new HardwareSequences());
   }

   /** One volume of {@link #SLICES} slices, each slice imaged by both cameras. */
   private AcquisitionEvent volumeOnTwoCameras() throws Exception {
      return volumeOnTwoCameras(null);
   }

   /** The same volume, with the given timeout on every event, or none when it is null. */
   private AcquisitionEvent volumeOnTwoCameras(Double timeoutMs) throws Exception {
      List<AcquisitionEvent> frames = new ArrayList<>();
      for (int z = 0; z < SLICES; z++) {
         for (String camera : new String[] {CORE_CAMERA, OTHER_CAMERA}) {
            AcquisitionEvent e = new AcquisitionEvent((AcquisitionAPI) acq_);
            e.setAxisPosition("z", z);
            e.setCameraDeviceName(camera);
            e.setExposure(10.0);
            e.setTimeoutMs(timeoutMs);
            frames.add(e);
         }
      }
      return new AcquisitionEvent(frames);
   }

   /**
    * Two cameras behind one core. The first pop fills the buffer with every frame but the late
    * camera's last one (the other camera by default), and the camera that delivered all of its
    * frames stops. The late frame arrives on the given empty pop and its camera then stops; with
    * a negative count it never arrives and the camera stops at the first empty pop; with
    * {@code Integer.MAX_VALUE} it never arrives and the camera runs until it is stopped.
    */
   private static final class TwoCameraCore extends RecordingCMMCore {
      private final int emptyPopsBeforeLateFrame_;
      private final Deque<String> buffer_ = new ArrayDeque<>();
      private final Map<String, Integer> requested_ = new HashMap<>();
      private final Map<String, Boolean> running_ = new HashMap<>();
      private String lateCamera_ = OTHER_CAMERA;
      private String throwingCamera_ = null;
      private String stopRefusedCamera_ = null;
      private String stopIgnoredCamera_ = null;
      private String slowCamera_ = null;
      private boolean slowCameraStopAsked_ = false;
      final CountDownLatch stopAsked = new CountDownLatch(1);
      final CountDownLatch firstEmptyPop = new CountDownLatch(1);
      int pollsUntilStopped = 0;
      private boolean filled_ = false;
      private int emptyPops_ = 0;
      final List<String> logged = new ArrayList<>();
      int framesPopped = 0;

      TwoCameraCore(int emptyPopsBeforeLateFrame) {
         super("Z", "XY", "", CORE_CAMERA);
         emptyPopsBeforeLateFrame_ = emptyPopsBeforeLateFrame;
      }

      /** The camera whose last frame is late or never arrives. */
      void lastFrameMissingFrom(String camera) {
         lateCamera_ = camera;
      }

      /** The camera that throws when asked whether it is running or told to stop. */
      void throwsOnRunningCheckOrStop(String camera) {
         throwingCamera_ = camera;
      }

      /** The camera whose stop is refused while it keeps reporting running. */
      void stopRefused(String camera) {
         stopRefusedCamera_ = camera;
      }

      /** The camera whose stop returns while it keeps reporting running. */
      void stopIgnored(String camera) {
         stopIgnoredCamera_ = camera;
      }

      /** The camera that keeps reporting running for this many asks after its stop returned. */
      void stopsAfterPolls(String camera, int polls) {
         slowCamera_ = camera;
         pollsUntilStopped = polls;
      }

      boolean loggedMentions(String text) {
         for (String message : logged) {
            if (message.contains(text)) {
               return true;
            }
         }
         return false;
      }

      private void throwIfThrowingCamera(String camera) throws Exception {
         if (camera.equals(throwingCamera_)) {
            throw new Exception(
                  "Error in device \"" + camera + "\": Unknown error in the device (1)");
         }
      }

      @Override
      public void startSequenceAcquisition(String camera, int numImages, double intervalMs,
                                           boolean stopOnOverflow) {
         requested_.put(camera, numImages);
         running_.put(camera, true);
      }

      private void fillOnce() {
         if (filled_) {
            return;
         }
         filled_ = true;
         String doneCamera = lateCamera_.equals(CORE_CAMERA) ? OTHER_CAMERA : CORE_CAMERA;
         int doneFrames = requested_.getOrDefault(doneCamera, 0);
         int lateFrames = requested_.getOrDefault(lateCamera_, 0);
         for (int k = 0; k < Math.max(doneFrames, lateFrames); k++) {
            if (k < doneFrames) {
               buffer_.add(doneCamera);
            }
            if (k < lateFrames - 1) {
               buffer_.add(lateCamera_);
            }
         }
         running_.put(doneCamera, false);
      }

      @Override
      public TaggedImage popNextTaggedImage() throws Exception {
         fillOnce();
         if (buffer_.isEmpty()) {
            emptyPops_++;
            firstEmptyPop.countDown();
            if (emptyPopsBeforeLateFrame_ < 0) {
               running_.put(lateCamera_, false);
            } else if (emptyPops_ == emptyPopsBeforeLateFrame_) {
               buffer_.add(lateCamera_);
               running_.put(lateCamera_, false);
            }
            throw new Exception("Circular buffer is empty");
         }
         JSONObject tags = new JSONObject();
         tags.put("Camera", buffer_.poll());
         framesPopped++;
         return new TaggedImage(new byte[1], tags);
      }

      @Override
      public boolean isSequenceRunning() {
         return running_.getOrDefault(CORE_CAMERA, false);
      }

      @Override
      public boolean isSequenceRunning(String camera) throws Exception {
         throwIfThrowingCamera(camera);
         if (camera.equals(slowCamera_) && slowCameraStopAsked_ && pollsUntilStopped > 0) {
            pollsUntilStopped--;
            if (pollsUntilStopped == 0) {
               running_.put(camera, false);
            }
            return true;
         }
         return running_.getOrDefault(camera, false);
      }

      @Override
      public int getRemainingImageCount() {
         return buffer_.size();
      }

      @Override
      public boolean isBufferOverflowed() {
         return false;
      }

      @Override
      public long getNumberOfCameraChannels() {
         return 1;
      }

      @Override
      public double getExposure() {
         return 10.0;
      }

      @Override
      public double getPixelSizeUm() {
         return 1.0;
      }

      @Override
      public void stopSequenceAcquisition() {
         running_.put(CORE_CAMERA, false);
      }

      @Override
      public void stopSequenceAcquisition(String camera) throws Exception {
         throwIfThrowingCamera(camera);
         if (camera.equals(stopRefusedCamera_)) {
            throw new Exception(
                  "Error in device \"" + camera + "\": Unknown error in the device (1)");
         }
         stopAsked.countDown();
         if (camera.equals(slowCamera_)) {
            slowCameraStopAsked_ = true;
         } else if (!camera.equals(stopIgnoredCamera_)) {
            running_.put(camera, false);
         }
      }

      @Override
      public void clearCircularBuffer() {
         buffer_.clear();
      }

      @Override
      public void logMessage(String message) {
         logged.add(message);
      }

      /** Acts like a core with debug logging off, so a {@code debugOnly} message is dropped. */
      @Override
      public void logMessage(String message, boolean debugOnly) {
         if (!debugOnly) {
            logged.add(message);
         }
      }
   }
}
