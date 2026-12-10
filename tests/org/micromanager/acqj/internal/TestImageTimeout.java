package org.micromanager.acqj.internal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import mmcorej.TaggedImage;
import org.junit.Before;
import org.junit.Test;
import org.micromanager.acqj.api.AcquisitionAPI;
import org.micromanager.acqj.example.BlackHoleDataSink;
import org.micromanager.acqj.main.Acquisition;
import org.micromanager.acqj.main.AcquisitionEvent;

/** What the engine does when waiting for images times out. */
public class TestImageTimeout {

   private static final double TIMEOUT_MS = 100.0;
   private static final String TIMEOUT_LOG = "Timeout while acquiring images";

   private StarvingCore core_;
   private Acquisition acq_;

   @Before
   public void setUp() throws Exception {
      EngineTestHarness.resetEngineSingleton();
      core_ = new StarvingCore();
      new Engine(core_);
      // initialize=false avoids makeSummaryMD(), which needs the native core.
      acq_ = new Acquisition(new BlackHoleDataSink(), false);
   }

   @Test(timeout = 10000)
   public void timeoutLoggedAndAcquisitionContinuesByDefault() throws Exception {
      acq_.submitEventIterator(volume());
      acq_.submitEventIterator(volume());
      acq_.finish();
      acq_.waitForCompletion();

      assertFalse("a timeout should not abort by default", acq_.isAbortRequested());
      acq_.checkForExceptions();
      assertEquals("the second volume should have been started after the first timed out",
            2, core_.starts);
      assertEquals("each timeout should be in the core log: " + core_.logged,
            2, core_.countLogged(TIMEOUT_LOG));
   }

   @Test(timeout = 10000)
   public void timeoutEndsAcquisitionWhenSetToAbort() throws Exception {
      acq_.setAbortOnTimeout(true);

      Future<?> timedOut = acq_.submitEventIterator(volume());
      acq_.submitEventIterator(volume());
      acq_.finish();
      acq_.waitForCompletion();

      assertThrows(ExecutionException.class, timedOut::get);
      assertTrue("the acquisition should be aborted", acq_.isAbortRequested());
      HardwareControlException thrown = assertThrows(HardwareControlException.class,
            acq_::checkForExceptions);
      assertTrue("the error should name the timeout: " + thrown.getMessage(),
            String.valueOf(thrown.getMessage()).contains("Timeout"));
      assertEquals("no volume should be started after the abort", 1, core_.starts);
      assertEquals("the timeout should be in the core log: " + core_.logged,
            1, core_.countLogged(TIMEOUT_LOG));
   }

   /** Events of one volume that the engine merges into one hardware sequence. */
   private Iterator<AcquisitionEvent> volume() {
      List<AcquisitionEvent> events = new ArrayList<>();
      for (int z = 0; z < 3; z++) {
         AcquisitionEvent e = new AcquisitionEvent((AcquisitionAPI) acq_);
         e.setAxisPosition("z", z);
         e.setExposure(10.0);
         e.setTimeoutMs(TIMEOUT_MS);
         events.add(e);
      }
      return events.iterator();
   }

   /** A core whose camera starts every sequence and never delivers a frame. */
   private static final class StarvingCore extends RecordingCMMCore {
      final List<String> logged = new ArrayList<>();
      int starts = 0;
      private boolean running_ = false;

      StarvingCore() {
         super("Z", "XY", "", "Cam");
      }

      int countLogged(String prefix) {
         int n = 0;
         for (String message : logged) {
            if (message.startsWith(prefix)) {
               n++;
            }
         }
         return n;
      }

      @Override
      public void startSequenceAcquisition(String camera, int numImages, double intervalMs,
                                           boolean stopOnOverflow) {
         starts++;
         running_ = true;
      }

      @Override
      public TaggedImage popNextTaggedImage() throws Exception {
         throw new Exception("Circular buffer is empty");
      }

      @Override
      public boolean isSequenceRunning() {
         return running_;
      }

      @Override
      public boolean isSequenceRunning(String camera) {
         return running_;
      }

      @Override
      public void stopSequenceAcquisition() {
         running_ = false;
      }

      @Override
      public void stopSequenceAcquisition(String camera) {
         running_ = false;
      }

      @Override
      public int getRemainingImageCount() {
         return 0;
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
      public void clearCircularBuffer() {
      }

      /** mmcorej.DeviceType cannot load without the native library. */
      @Override
      public mmcorej.DeviceType getDeviceType(String device) throws Exception {
         throw new Exception("no native core in this test");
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
