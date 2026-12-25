package featurecat.lizzie.analysis.remote;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.jdi.Bootstrap;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.event.ClassPrepareEvent;
import com.sun.jdi.event.Event;
import com.sun.jdi.event.EventSet;
import com.sun.jdi.event.ModificationWatchpointEvent;
import com.sun.jdi.event.VMDeathEvent;
import com.sun.jdi.event.VMDisconnectEvent;
import com.sun.jdi.request.EventRequest;
import featurecat.lizzie.logging.DiagnosticModule;
import featurecat.lizzie.logging.LoggingLimits;
import featurecat.lizzie.logging.LoggingRuntime;
import featurecat.lizzie.logging.LoggingSettings;
import featurecat.lizzie.logging.SharedDiagnosticLogs;
import featurecat.lizzie.logging.TraceScope;
import featurecat.lizzie.logging.WorkDirectoryResolution;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipFile;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

public class KataGoAnalysisWebSocketTransportTest {
  private static final int STARTUP_END_MILLIS = 60_000;

  @ParameterizedTest
  @ValueSource(strings = {"42kata-set-rules japanese", "42\tkata-set-rules\tjapanese",
      "00042 kata-set-rules japanese # chinese", "42 ka\u0001ta-set-rules japanese",
      "42 ka한ta-set-rules japanese"})
  void normalizedCommandsKeepTheirIdAndCommitTheRequestedRules(String command) throws Exception {
    try (TransportHarness harness = TransportHarness.open()) {
      assertEquals("=42\n\n", sendGtp(harness.transport, command));
      String rules = sendGtp(harness.transport, "43\tkata-get-rules # comment");
      assertTrue(rules.startsWith("=43 "), rules);
      assertTrue(rules.contains("TERRITORY"), rules);
      writeGtp(harness.transport, "44\tkata-analyze\tB\t10 # ownership true");
      assertEquals("=44\n", readAvailable(harness.transport.stdout()));
      JSONObject query = harness.webSocket.sentJson(0);
      assertFalse(query.optBoolean("includeOwnership"));
      assertTrue(query.get("rules").toString().contains("TERRITORY"));
    }
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', value = {"42unsupported-command|?42 unknown command",
      "42\tkata-set-rules invalid|?42 ", "42 kata-analyze-extra B 10|?42 unknown command",
      "42 123 kata-analyze B 10|?42 unknown command", "42 # empty|?42 empty command",
      "0000000001 name|? invalid GTP command ID", "2147483648 name|? invalid GTP command ID"})
  void rejectedCommandsKeepRepliesBoundAndDoNotStartAnalysis(String command, String error)
      throws Exception {
    try (TransportHarness harness = TransportHarness.open()) {
      String response = sendGtp(harness.transport, command);
      assertTrue(response.startsWith(error), response);
      assertTrue(harness.webSocket.sentTexts.isEmpty());
      assertEquals("=45 KataGo\n\n", sendGtp(harness.transport, "45name # ignored"));
    }
  }

  @Test
  void analysisFramesExposeOnlyMetadataInFullTraceAndExport(@TempDir Path tempDir) throws Exception {
    LoggingRuntime.current().ifPresent(LoggingRuntime::shutdown);
    LoggingRuntime runtime =
        LoggingRuntime.initialize(
            new WorkDirectoryResolution(tempDir, List.of()),
            new LoggingLimits(64, 32, 32, 32, 7, 1_000_000, 256_000));
    try {
      runtime.applySettings(LoggingSettings.defaults().withDiagnosticsEnabled(true)
          .withDiagnosticModules(EnumSet.of(DiagnosticModule.NETWORK_REMOTE)));
      try (TransportHarness harness = TransportHarness.open()) {
        writeGtp(harness.transport, "7 kata-analyze B 10");
        assertFalse(Files.exists(tempDir.resolve("logs/network-trace.log")));
      }
      var scopes = EnumSet.of(TraceScope.NETWORK_WEBSOCKET);
      runtime.startFullTrace(scopes);
      try (TransportHarness harness = TransportHarness.open()) {
        String rule = "RemoteRulesExtensionA7";
        String reply = "UnclassifiedServerEchoB2";
        var rules = new JSONObject().put("extra", rule);
        assertEquals("=6\n\n", sendGtp(harness.transport, "6 kata-set-rules " + rules));
        writeGtp(harness.transport, "7 kata-analyze B 10");
        JSONObject query = harness.webSocket.sentJson(0);
        assertEquals(rule, query.getJSONObject("rules").getString("extra"));
        writeGtp(harness.transport, "8 stop");
        assertEquals(query.getString("id"), harness.webSocket.sentJson(1).getString("terminateId"));
        harness.webSocket.emit(new JSONObject().put("id", query.getString("id"))
            .put("warning", reply + rule));
        assertTrue(readAvailable(harness.transport.stderr()).contains(reply + rule));
        Path zip = SharedDiagnosticLogs.assertAppAndBundle(runtime, "network event=http method=WS", rule, reply);
        String trace = Files.readString(tempDir.resolve("logs/network-trace.log"));
        String send = "websocket frame direction=send characters=";
        String recv = "websocket frame direction=recv characters=";
        assertTrue(trace.contains(send + harness.webSocket.sentTexts.get(0).length()), trace);
        assertTrue(trace.contains(send + harness.webSocket.sentTexts.get(1).length()), trace);
        assertTrue(trace.contains(recv), trace);
        assertFalse(trace.contains(rule), trace);
        assertFalse(trace.contains(reply), trace);
        try (var archive = new ZipFile(zip.toFile())) {
          var entry = archive.getEntry("logs/lizzie/network-trace.log");
          assertNotNull(entry);
          try (var input = archive.getInputStream(entry)) {
            String content = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(content.contains(send) && content.contains(recv), content);
          }
        }
      }
    } finally {
      LoggingRuntime.current().ifPresent(LoggingRuntime::shutdown);
    }
  }

  @Test
  void streamsNumberedAnalyzeAsOneCompleteGtpResponse() throws Exception {
    try (TransportHarness harness = TransportHarness.open()) {
      writeGtp(harness.transport, "7 kata-analyze B 10");
      JSONObject query = harness.webSocket.sentJson(0);
      String queryId = query.getString("id");

      assertEquals("=7\n", readAvailable(harness.transport.stdout()));

      harness.webSocket.emit(analysisResponse(queryId, true, "Q16", 12));
      harness.webSocket.emit(analysisResponse(queryId, false, "D4", 24));

      assertEquals(
          "info move Q16 visits 12 order 0\n" + "info move D4 visits 24 order 0\n\n",
          readAvailable(harness.transport.stdout()));
    }
  }

  @Test
  void acknowledgesStopAfterTerminateAckThenAnalysisFinal() throws Exception {
    try (TransportHarness harness = TransportHarness.open()) {
      writeGtp(harness.transport, "7 kata-analyze B 10");
      String queryId = harness.webSocket.sentJson(0).getString("id");
      assertEquals("=7\n", readAvailable(harness.transport.stdout()));

      writeGtp(harness.transport, "8 stop");
      JSONObject terminate = harness.webSocket.sentJson(1);
      assertEquals("terminate", terminate.getString("action"));
      assertEquals(queryId, terminate.getString("terminateId"));
      assertEquals("", readAvailable(harness.transport.stdout()));

      harness.webSocket.emit(terminate);
      assertEquals("", readAvailable(harness.transport.stdout()));
      harness.webSocket.emit(finalWithoutResults(queryId));
      assertEquals("\n=8\n\n", readAvailable(harness.transport.stdout()));

      harness.webSocket.emit(terminate);
      harness.webSocket.emit(finalWithoutResults(queryId));
      assertEquals("", readAvailable(harness.transport.stdout()));
    }
  }

  @Test
  void acknowledgesStopAfterAnalysisFinalThenTerminateAck() throws Exception {
    try (TransportHarness harness = TransportHarness.open()) {
      writeGtp(harness.transport, "17 kata-analyze W 10");
      String queryId = harness.webSocket.sentJson(0).getString("id");
      assertEquals("=17\n", readAvailable(harness.transport.stdout()));

      writeGtp(harness.transport, "18 stop");
      JSONObject terminate = harness.webSocket.sentJson(1);
      harness.webSocket.emit(finalWithoutResults(queryId));
      assertEquals("\n", readAvailable(harness.transport.stdout()));

      harness.webSocket.emit(terminate);
      assertEquals("=18\n\n", readAvailable(harness.transport.stdout()));

      harness.webSocket.emit(finalWithoutResults(queryId));
      harness.webSocket.emit(terminate);
      assertEquals("", readAvailable(harness.transport.stdout()));
    }
  }

  @Test
  void buffersRemoteResponseUntilAnalyzeSendSucceeds() throws Exception {
    try (TransportHarness harness = TransportHarness.open()) {
      CompletableFuture<WebSocket> sendResult = harness.webSocket.deferNextSend();
      writeGtp(harness.transport, "27 kata-analyze B 10");
      String queryId = harness.webSocket.sentJson(0).getString("id");

      harness.webSocket.emit(analysisResponse(queryId, true, "Q16", 12));
      assertEquals("", readAvailable(harness.transport.stdout()));
      assertTrue(harness.transport.isOpen());

      sendResult.complete(harness.webSocket);
      assertEquals(
          "=27\ninfo move Q16 visits 12 order 0\n", readAvailable(harness.transport.stdout()));
    }
  }

  @Test
  void activeQueryKeepsItsParameterSnapshotAndLaterQueriesUseCommittedValues() throws Exception {
    try (TransportHarness harness = TransportHarness.open()) {
      assertEquals("=\n\n", sendGtp(harness.transport, "kata-set-param maxTime 1.25"));
      assertEquals("=\n\n", sendGtp(harness.transport, "kata-set-param maxVisits 125"));
      assertEquals(
          "=\n\n", sendGtp(harness.transport, "kata-set-param playoutDoublingAdvantage -1"));
      assertEquals(
          "=\n\n", sendGtp(harness.transport, "kata-set-param analysisWideRootNoise 0.25"));

      CompletableFuture<WebSocket> sendResult = harness.webSocket.deferNextSend();
      writeGtp(harness.transport, "201 genmove B");
      JSONObject active = harness.webSocket.sentJson(0);
      assertEquals(125L, active.getLong("maxVisits"));
      assertEquals(1.25, active.getJSONObject("overrideSettings").getDouble("maxTime"));
      assertEquals(-1.0, playoutDoublingAdvantage(active));

      assertEquals("=211\n\n", sendGtp(harness.transport, "211 kata-set-param maxTime 2.5"));
      assertEquals("=212\n\n", sendGtp(harness.transport, "212 kata-set-param maxVisits 250"));
      assertEquals(
          "=213\n\n", sendGtp(harness.transport, "213 kata-set-param playoutDoublingAdvantage 2"));
      assertEquals(
          "=214\n\n", sendGtp(harness.transport, "214 kata-set-param analysisWideRootNoise 0.5"));

      assertEquals(125L, active.getLong("maxVisits"));
      assertEquals(1.25, active.getJSONObject("overrideSettings").getDouble("maxTime"));
      assertEquals(-1.0, playoutDoublingAdvantage(active));
      assertEquals(1, harness.webSocket.sentTexts.size());

      sendResult.complete(harness.webSocket);
      assertEquals("", readAvailable(harness.transport.stdout()));
      harness.webSocket.emit(analysisResponse(active.getString("id"), false, "Q16", 125));
      assertEquals(
          "info move Q16 visits 125 order 0\n=201 Q16\n\n",
          readAvailable(harness.transport.stdout()));

      writeGtp(harness.transport, "221 genmove W");
      JSONObject nextMove = harness.webSocket.sentJson(1);
      assertEquals(250L, nextMove.getLong("maxVisits"));
      assertEquals(2.5, nextMove.getJSONObject("overrideSettings").getDouble("maxTime"));
      assertEquals(2.0, playoutDoublingAdvantage(nextMove));
      harness.webSocket.emit(analysisResponse(nextMove.getString("id"), false, "D4", 250));
      assertEquals(
          "info move D4 visits 250 order 0\n=221 D4\n\n",
          readAvailable(harness.transport.stdout()));

      writeGtp(harness.transport, "231 kata-analyze B 10");
      JSONObject nextAnalysis = harness.webSocket.sentJson(2);
      assertEquals(2.0, playoutDoublingAdvantage(nextAnalysis));
      assertEquals(0.5, nextAnalysis.getJSONObject("overrideSettings").getDouble("wideRootNoise"));
      assertEquals("=231\n", readAvailable(harness.transport.stdout()));
      harness.webSocket.emit(finalWithoutResults(nextAnalysis.getString("id")));
      assertEquals("\n", readAvailable(harness.transport.stdout()));
    }
  }

  @Test
  void parameterUpdateAndStopDuringPendingSendKeepOneTerminalResponse() throws Exception {
    try (TransportHarness harness = TransportHarness.open()) {
      CompletableFuture<WebSocket> sendResult = harness.webSocket.deferNextSend();
      writeGtp(harness.transport, "301 kata-analyze B 10");
      JSONObject active = harness.webSocket.sentJson(0);

      assertEquals(
          "=311\n\n",
          sendGtp(harness.transport, "311 kata-set-param playoutDoublingAdvantage 1.5"));
      writeGtp(harness.transport, "302 stop");
      JSONObject terminate = harness.webSocket.sentJson(1);
      harness.webSocket.emit(terminate);
      harness.webSocket.emit(finalWithoutResults(active.getString("id")));
      assertEquals("", readAvailable(harness.transport.stdout()));

      sendResult.complete(harness.webSocket);
      assertEquals("=301\n\n=302\n\n", readAvailable(harness.transport.stdout()));

      harness.webSocket.emit(terminate);
      harness.webSocket.emit(finalWithoutResults(active.getString("id")));
      assertEquals("", readAvailable(harness.transport.stdout()));
      assertEquals(2, harness.webSocket.sentTexts.size());

      writeGtp(harness.transport, "303 kata-analyze W 10");
      JSONObject next = harness.webSocket.sentJson(2);
      assertEquals(1.5, playoutDoublingAdvantage(next));
      assertEquals("=303\n", readAvailable(harness.transport.stdout()));
      harness.webSocket.emit(finalWithoutResults(next.getString("id")));
      assertEquals("\n", readAvailable(harness.transport.stdout()));
    }
  }

  @Test
  void unnumberedStopStillWaitsForBothRemoteTerminalEvents() throws Exception {
    try (TransportHarness harness = TransportHarness.open()) {
      writeGtp(harness.transport, "kata-analyze B 10");
      String queryId = harness.webSocket.sentJson(0).getString("id");
      assertEquals("=\n", readAvailable(harness.transport.stdout()));

      writeGtp(harness.transport, "stop");
      JSONObject terminate = harness.webSocket.sentJson(1);
      harness.webSocket.emit(finalWithoutResults(queryId));
      assertEquals("\n", readAvailable(harness.transport.stdout()));

      harness.webSocket.emit(terminate);
      assertEquals("=\n\n", readAvailable(harness.transport.stdout()));
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void rulesBarrierOrdersQueuedCommandsAndWaitsForQuerySend(boolean explicitStop) throws Exception {
    try (TransportHarness harness = TransportHarness.open()) {
      CompletableFuture<WebSocket> send = harness.webSocket.deferNextSend();
      writeGtp(harness.transport, "10 kata-analyze B 10");
      String id = harness.webSocket.sentJson(0).getString("id");
      if (explicitStop) writeGtp(harness.transport, "11 stop");
      writeGtp(harness.transport, "12 KATA-SET-RULES japanese");
      writeGtp(harness.transport, "13 kata-set-rules chinese");
      writeGtp(harness.transport, "14 kata-get-rules");
      writeGtp(harness.transport, "15 stop");
      writeGtp(harness.transport, "16 KATA-ANALYZE B 10");
      assertEquals(2, harness.webSocket.sentTexts.size());
      assertEquals("", readAvailable(harness.transport.stdout()));
      JSONObject terminate = harness.webSocket.sentJson(1);
      harness.webSocket.emit(terminate);
      harness.webSocket.emit(finalWithoutResults(id));
      assertEquals("", readAvailable(harness.transport.stdout()));
      send.complete(harness.webSocket);
      String output = readAvailable(harness.transport.stdout());
      assertTrue(output.startsWith("=10\n\n" + (explicitStop ? "=11\n\n" : "")
          + "=12\n\n=13\n\n=14 "), output);
      assertTrue(output.endsWith("\n\n=15\n\n=16\n"), output);
      assertEquals("AREA", harness.webSocket.sentJson(2).getJSONObject("rules").getString("scoring"));
      harness.webSocket.emit(terminate);
      harness.webSocket.emit(analysisResponse(id, true, "Q16", 999));
      assertEquals("", readAvailable(harness.transport.stdout()));
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"GENMOVE B", "KATA-GENMOVE_ANALYZE B 10"})
  void rulesBarrierPreservesPendingGenmoveResponse(String command) throws Exception {
    try (TransportHarness harness = TransportHarness.open()) {
      writeGtp(harness.transport, "10 " + command);
      String id = harness.webSocket.sentJson(0).getString("id");
      writeGtp(harness.transport, "11 kata-set-rules japanese");
      writeGtp(harness.transport, "12 KATA-ANALYZE W 10");
      assertEquals("", readAvailable(harness.transport.stdout()));
      harness.webSocket.emit(harness.webSocket.sentJson(1));
      assertEquals("", readAvailable(harness.transport.stdout()));
      harness.webSocket.emit(analysisResponse(id, false, "D4", 100));
      String output = readAvailable(harness.transport.stdout());
      assertTrue(output.endsWith("=10 D4\n\n=11\n\n=12\n"), output);
      JSONObject successor = harness.webSocket.sentJson(2);
      assertEquals("TERRITORY", successor.getJSONObject("rules").getString("scoring"));
      assertEquals(java.util.List.of(java.util.List.of("B", "D4")),
          successor.getJSONArray("moves").toList());
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void loadSgfDrainsOldQueryEvenWhenFileIsRejected(boolean valid) throws Exception {
    Path snapshot = Files.createTempFile("CaseSensitive-한글#", ".sgf");
    try (TransportHarness harness = TransportHarness.open()) {
      Files.writeString(snapshot, valid ? "(;FF[4]GM[1]CA[UTF-8]SZ[9]PL[B])" : "invalid");
      writeGtp(harness.transport, "30 kata-analyze B 10");
      String id = harness.webSocket.sentJson(0).getString("id");
      readAvailable(harness.transport.stdout());
      writeGtp(harness.transport, "31LOADSGF " + snapshot);
      assertEquals("", readAvailable(harness.transport.stdout()));
      harness.webSocket.emit(finalWithoutResults(id));
      harness.webSocket.emit(harness.webSocket.sentJson(1));
      String output = readAvailable(harness.transport.stdout());
      assertTrue(output.startsWith(valid ? "\n=31\n\n" : "\n?31 "), output);
      assertEquals("=32\n", sendGtp(harness.transport, "32 KATA-ANALYZE B 10"));
      assertEquals(valid ? 9 : 19, harness.webSocket.sentJson(2).getInt("boardXSize"));
    } finally {
      Files.deleteIfExists(snapshot);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"terminate-send", "server-error", "close", "quit", "timeout"})
  void failedRulesDrainCannotAcknowledgeOrExecuteDeferredCommands(String failure) throws Exception {
    try (TransportHarness harness = TransportHarness.open()) {
      writeGtp(harness.transport, "20 kata-analyze B 10");
      String id = harness.webSocket.sentJson(0).getString("id");
      readAvailable(harness.transport.stdout());
      if (failure.equals("terminate-send")) harness.webSocket.failNextSend(new IOException("failed"));
      writeGtp(harness.transport, "21 kata-set-rules japanese");
      if (failure.equals("server-error")) {
        harness.webSocket.emit(new JSONObject().put("id", id).put("error", "failed"));
      } else if (failure.equals("close")) {
        harness.closeFromServer(1001, "closed");
      } else if (failure.equals("quit")) {
        writeGtp(harness.transport, "22 quit");
      } else if (failure.equals("timeout")) {
        var field = KataGoAnalysisWebSocketTransport.class.getDeclaredField("activeQuery");
        field.setAccessible(true);
        Object query = field.get(harness.transport);
        var expire = KataGoAnalysisWebSocketTransport.class.getDeclaredMethod("expireStop", query.getClass());
        expire.setAccessible(true);
        expire.invoke(harness.transport, query); // controlled deadline, no 20-second sleep
      }
      assertFalse(harness.transport.isOpen());
      String output = readAvailable(harness.transport.stdout());
      assertFalse(output.contains("=21"), output);
      assertEquals(2, harness.webSocket.sentTexts.size());
      assertEof(harness.transport.stdout());
    }
  }

  @Test
  void duplicateStopAndTerminalEventsCompleteOnlyOnce() throws Exception {
    try (TransportHarness harness = TransportHarness.open()) {
      writeGtp(harness.transport, "147 kata-analyze B 10");
      String queryId = harness.webSocket.sentJson(0).getString("id");
      assertEquals("=147\n", readAvailable(harness.transport.stdout()));

      writeGtp(harness.transport, "148 stop");
      JSONObject terminate = harness.webSocket.sentJson(1);
      writeGtp(harness.transport, "148 stop");
      assertEquals(2, harness.webSocket.sentTexts.size());

      harness.webSocket.emit(terminate);
      harness.webSocket.emit(terminate);
      harness.webSocket.emit(finalWithoutResults(queryId));
      harness.webSocket.emit(finalWithoutResults(queryId));

      assertEquals("\n=148\n\n", readAvailable(harness.transport.stdout()));
    }
  }

  @Test
  void lateResponseRemainsIgnoredAfterMoreThanRecentHistoryWindow() throws Exception {
    try (TransportHarness harness = TransportHarness.open()) {
      JSONObject firstFinal = null;
      for (int index = 0; index < 70; index++) {
        writeGtp(harness.transport, "kata-analyze B 10");
        String queryId = harness.webSocket.sentJson(index).getString("id");
        JSONObject terminal = finalWithoutResults(queryId);
        if (firstFinal == null) {
          firstFinal = terminal;
        }
        harness.webSocket.emit(terminal);
        assertEquals("=\n\n", readAvailable(harness.transport.stdout()));
      }

      writeGtp(harness.transport, "177 kata-analyze B 10");
      String activeQueryId = harness.webSocket.sentJson(70).getString("id");
      assertEquals("=177\n", readAvailable(harness.transport.stdout()));

      harness.webSocket.emit(firstFinal);
      assertTrue(harness.transport.isOpen());
      assertEquals("", readAvailable(harness.transport.stdout()));

      harness.webSocket.emit(finalWithoutResults(activeQueryId));
      assertEquals("\n", readAvailable(harness.transport.stdout()));
    }
  }

  @Test
  void analyzeSendFailureReturnsOneErrorBeforeHeaderAndClosesStreams() throws Exception {
    try (TransportHarness harness = TransportHarness.open()) {
      harness.webSocket.failNextSend(new IOException("send failed"));

      writeGtp(harness.transport, "37 kata-analyze B 10");

      String stdout = readAvailable(harness.transport.stdout());
      assertTrue(stdout.startsWith("?37 "));
      assertTrue(stdout.contains("send failed"));
      assertEof(harness.transport.stdout());
      String stderr = readAvailable(harness.transport.stderr());
      assertTrue(stderr.contains("send failed"));
      assertEof(harness.transport.stderr());
      assertFalse(harness.transport.isOpen());
    }
  }

  @Test
  void bufferedRemoteErrorBeforeHeaderReturnsOneGtpError() throws Exception {
    try (TransportHarness harness = TransportHarness.open()) {
      CompletableFuture<WebSocket> sendResult = harness.webSocket.deferNextSend();
      writeGtp(harness.transport, "47 kata-analyze B 10");
      String queryId = harness.webSocket.sentJson(0).getString("id");
      harness.webSocket.emit(new JSONObject().put("id", queryId).put("error", "bad query"));

      sendResult.complete(harness.webSocket);

      String stdout = readAvailable(harness.transport.stdout());
      assertTrue(stdout.startsWith("?47 "));
      assertTrue(stdout.contains("bad query"));
      assertFalse(stdout.startsWith("=47"));
      assertEof(harness.transport.stdout());
    }
  }

  @Test
  void remoteErrorAfterHeaderEndsStreamWithoutInjectingSecondGtpResponse() throws Exception {
    try (TransportHarness harness = TransportHarness.open()) {
      writeGtp(harness.transport, "57 kata-analyze B 10");
      String queryId = harness.webSocket.sentJson(0).getString("id");
      assertEquals("=57\n", readAvailable(harness.transport.stdout()));

      harness.webSocket.emit(new JSONObject().put("id", queryId).put("error", "remote failed"));

      assertEquals("", readAvailable(harness.transport.stdout()));
      assertEof(harness.transport.stdout());
      assertTrue(readAvailable(harness.transport.stderr()).contains("remote failed"));
      assertEof(harness.transport.stderr());
      assertFalse(harness.transport.isOpen());
    }
  }

  @Test
  void malformedJsonAfterHeaderTerminatesTransport() throws Exception {
    try (TransportHarness harness = TransportHarness.open()) {
      writeGtp(harness.transport, "67 kata-analyze B 10");
      assertEquals("=67\n", readAvailable(harness.transport.stdout()));

      harness.webSocket.emitRaw("{not-json");

      assertEof(harness.transport.stdout());
      assertTrue(readAvailable(harness.transport.stderr()).contains("无法解析"));
      assertEof(harness.transport.stderr());
    }
  }

  @Test
  void missingQueryIdAfterHeaderTerminatesTransport() throws Exception {
    try (TransportHarness harness = TransportHarness.open()) {
      writeGtp(harness.transport, "77 kata-analyze B 10");
      assertEquals("=77\n", readAvailable(harness.transport.stdout()));

      harness.webSocket.emit(new JSONObject().put("isDuringSearch", false));

      assertEof(harness.transport.stdout());
      assertTrue(readAvailable(harness.transport.stderr()).contains("缺少查询 ID"));
    }
  }

  @Test
  void wrongQueryIdAfterHeaderTerminatesTransport() throws Exception {
    try (TransportHarness harness = TransportHarness.open()) {
      writeGtp(harness.transport, "87 kata-analyze B 10");
      assertEquals("=87\n", readAvailable(harness.transport.stdout()));

      harness.webSocket.emit(
          new JSONObject().put("id", "other-query").put("isDuringSearch", false));

      assertEof(harness.transport.stdout());
      assertTrue(readAvailable(harness.transport.stderr()).contains("错误的查询 ID"));
    }
  }

  @Test
  void missingSearchStateAfterHeaderTerminatesTransport() throws Exception {
    try (TransportHarness harness = TransportHarness.open()) {
      writeGtp(harness.transport, "97 kata-analyze B 10");
      String queryId = harness.webSocket.sentJson(0).getString("id");
      assertEquals("=97\n", readAvailable(harness.transport.stdout()));

      harness.webSocket.emit(new JSONObject().put("id", queryId).put("turnNumber", 0));

      assertEof(harness.transport.stdout());
      assertTrue(readAvailable(harness.transport.stderr()).contains("isDuringSearch"));
    }
  }

  @Test
  void terminateSendFailureAfterHeaderClosesWithoutStopResponse() throws Exception {
    try (TransportHarness harness = TransportHarness.open()) {
      writeGtp(harness.transport, "107 kata-analyze B 10");
      assertEquals("=107\n", readAvailable(harness.transport.stdout()));
      harness.webSocket.failNextSend(new IOException("terminate failed"));

      writeGtp(harness.transport, "108 stop");

      assertEquals("", readAvailable(harness.transport.stdout()));
      assertEof(harness.transport.stdout());
      assertTrue(readAvailable(harness.transport.stderr()).contains("terminate failed"));
      assertFalse(harness.transport.isOpen());
    }
  }

  @Test
  void incompleteTerminateAckAfterHeaderTerminatesTransport() throws Exception {
    try (TransportHarness harness = TransportHarness.open()) {
      writeGtp(harness.transport, "157 kata-analyze B 10");
      assertEquals("=157\n", readAvailable(harness.transport.stdout()));
      writeGtp(harness.transport, "158 stop");
      JSONObject terminate = harness.webSocket.sentJson(1);

      harness.webSocket.emit(
          new JSONObject().put("id", terminate.getString("id")).put("action", "terminate"));

      assertEof(harness.transport.stdout());
      assertTrue(readAvailable(harness.transport.stderr()).contains("不完整的停止回执"));
      assertFalse(harness.transport.isOpen());
    }
  }

  @Test
  void webSocketCloseFinishesStdoutAndStderr() throws Exception {
    try (TransportHarness harness = TransportHarness.open()) {
      writeGtp(harness.transport, "117 kata-analyze B 10");
      String queryId = harness.webSocket.sentJson(0).getString("id");
      assertEquals("=117\n", readAvailable(harness.transport.stdout()));

      harness.webSocket.closeFromServer(1006, "lost");

      assertEof(harness.transport.stdout());
      assertTrue(readAvailable(harness.transport.stderr()).contains("1006 lost"));
      assertEof(harness.transport.stderr());
      assertFalse(harness.transport.isOpen());
      harness.webSocket.emit(finalWithoutResults(queryId));
      assertEof(harness.transport.stdout());
    }
  }

  @Test
  void webSocketErrorFinishesStdoutAndStderr() throws Exception {
    try (TransportHarness harness = TransportHarness.open()) {
      writeGtp(harness.transport, "127 kata-analyze B 10");
      String queryId = harness.webSocket.sentJson(0).getString("id");
      assertEquals("=127\n", readAvailable(harness.transport.stdout()));

      harness.webSocket.errorFromServer(new IOException("socket failed"));

      assertEof(harness.transport.stdout());
      assertTrue(readAvailable(harness.transport.stderr()).contains("socket failed"));
      assertEof(harness.transport.stderr());
      assertFalse(harness.transport.isOpen());
      harness.webSocket.emit(finalWithoutResults(queryId));
      assertEof(harness.transport.stdout());
    }
  }

  @Test
  void explicitCloseIsIdempotentAndFinishesStdoutAndStderr() throws Exception {
    TransportHarness harness = TransportHarness.open();
    writeGtp(harness.transport, "137 kata-analyze B 10");
    String queryId = harness.webSocket.sentJson(0).getString("id");
    assertEquals("=137\n", readAvailable(harness.transport.stdout()));

    harness.transport.close();
    harness.transport.close();

    assertEof(harness.transport.stdout());
    assertEof(harness.transport.stderr());
    assertFalse(harness.transport.isOpen());
    assertEquals(1, harness.webSocket.closeCount);
    harness.webSocket.emit(finalWithoutResults(queryId));
    assertEof(harness.transport.stdout());
  }

  @Test
  void abortEscalatesWhileGracefulWebSocketCloseIsBlocked() throws Exception {
    TransportHarness harness = TransportHarness.open();
    harness.webSocket.blockClose = true;
    AtomicReference<Throwable> gracefulFailure = new AtomicReference<>();
    AtomicReference<Throwable> abortFailure = new AtomicReference<>();
    Thread graceful =
        new Thread(
            () -> {
              try {
                harness.transport.close();
              } catch (Throwable failure) {
                gracefulFailure.set(failure);
              }
            },
            "blocked-katago-websocket-close");
    Thread abort =
        new Thread(
            () -> {
              try {
                harness.transport.abort();
                harness.transport.abort();
              } catch (Throwable failure) {
                abortFailure.set(failure);
              }
            },
            "katago-websocket-force-abort");
    try {
      graceful.start();
      assertTrue(harness.webSocket.closeEntered.await(2, TimeUnit.SECONDS));

      abort.start();
      abort.join(1_000L);

      assertFalse(abort.isAlive(), "abort must not wait for graceful WebSocket close");
      assertNull(abortFailure.get());
      assertEquals(1, harness.webSocket.closeCount);
      assertEquals(1, harness.webSocket.abortCount);
      assertEquals(List.of(), harness.webSocket.sentTexts);
      assertEof(harness.transport.stdout());
      assertEof(harness.transport.stderr());
      assertFalse(harness.transport.isOpen());
    } finally {
      harness.webSocket.allowClose.countDown();
      abort.join(2_000L);
      graceful.join(2_000L);
      assertFalse(graceful.isAlive());
      assertNull(gracefulFailure.get());
    }
  }

  @Test
  void abortCannotMissASocketBeingPublished(@TempDir Path directory) throws Exception {
    // As in AutomaticSaveInterruptionTest, JDI controls an actual production instruction in
    // a separate JVM. Suspend only startup, after its closed check and before putfield;
    // a pre-handshake latch cannot reproduce this race.
    var connector = Bootstrap.virtualMachineManager().defaultConnector();
    var arguments = connector.defaultArguments();
    String classpath =
        System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
    arguments.get("options").setValue("-cp \"" + classpath + "\"");
    Path abortFinished = directory.resolve("abort-finished");
    arguments.get("main").setValue(
        PublicationRace.class.getName() + " \"" + abortFinished + "\"");
    VirtualMachine vm = connector.launch(arguments);
    Process process = vm.process();
    try {
      assertTrue(vm.canWatchFieldModification(), "JVM must support the publication watchpoint");
      var prepare = vm.eventRequestManager().createClassPrepareRequest();
      prepare.addClassFilter(KataGoAnalysisWebSocketTransport.class.getName());
      prepare.setSuspendPolicy(EventRequest.SUSPEND_ALL);
      prepare.enable();
      boolean reached = false;
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
      while (!reached && System.nanoTime() < deadline) {
        EventSet events = vm.eventQueue().remove(1_000);
        if (events == null) continue;
        for (Event event : events) {
          if (event instanceof ClassPrepareEvent prepared) {
            var socket = prepared.referenceType().fieldByName("webSocket");
            assertNotNull(socket);
            var publication = vm.eventRequestManager().createModificationWatchpointRequest(socket);
            publication.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
            publication.enable();
          }
          if (event instanceof ModificationWatchpointEvent publication
              && publication.valueToBe() != null) {
            assertNull(publication.valueCurrent(), "socket must not have been published yet");
            publication.request().disable();
            process.getOutputStream().write(1);
            process.getOutputStream().flush();
            awaitAbortAttempt(vm, abortFinished);
            reached = true;
          }
          assertFalse(event instanceof VMDeathEvent || event instanceof VMDisconnectEvent,
              "startup exited before socket publication");
        }
        events.resume();
      }
      assertTrue(reached, "startup never reached socket publication");
      assertTrue(process.waitFor(10, TimeUnit.SECONDS), "publication race did not finish");
      assertEquals(0, process.exitValue(),
          new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8));
      assertTrue(Files.exists(abortFinished), "abort must complete after publication resumes");
    } finally {
      if (process.isAlive()) {
        process.destroyForcibly();
        assertTrue(process.waitFor(10, TimeUnit.SECONDS), "test JVM did not terminate");
      }
    }
  }

  private static void awaitAbortAttempt(VirtualMachine vm, Path finished) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (System.nanoTime() < deadline) {
      // Before the fix, abort completes against a null field. With shared ownership it waits
      // for startup's publication lock. Resume only after one of those schedules is observed.
      if (Files.exists(finished)) return;
      for (ThreadReference thread : vm.allThreads()) {
        if (thread.name().equals("publication-race-abort")
            && thread.status() == ThreadReference.THREAD_STATUS_MONITOR) return;
      }
      Thread.sleep(10);
    }
    throw new AssertionError("abort neither completed nor waited for publication");
  }

  public static final class PublicationRace {
    public static void main(String[] args) throws Exception {
      FakeWebSocket socket = new FakeWebSocket();
      KataGoAnalysisWebSocketTransport transport =
          new KataGoAnalysisWebSocketTransport(
              "ws://127.0.0.1:12345", new FakeHttpClient(socket));
      AtomicReference<Throwable> failure = new AtomicReference<>();
      Thread abort = new Thread(() -> {
        try {
          assertEquals(1, System.in.read());
          transport.abort();
          Files.writeString(Path.of(args[0]), "done");
        } catch (Throwable problem) {
          failure.set(problem);
        }
      }, "publication-race-abort");
      abort.setDaemon(true);
      abort.start();
      try {
        transport.start();
        abort.join(5_000);
        assertFalse(abort.isAlive(), "abort must complete once publication resumes");
        assertNull(failure.get());
        assertEquals(1, socket.abortCount, "abort lost the socket published after its closed check");
        assertTrue(socket.isInputClosed());
        assertTrue(socket.isOutputClosed());
        assertFalse(transport.isOpen());
        transport.abort();
        transport.close();
        assertEquals(1, socket.abortCount);
        assertEquals(0, socket.closeCount);
        assertEof(transport.stdout());
        readAvailable(transport.stderr());
        assertEof(transport.stderr());
      } finally {
        transport.abort();
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void failedStartupWaitRetainsLateConnectionUntilAbortFinishes(boolean timeout) throws Exception {
    FakeWebSocket socket = new FakeWebSocket();
    socket.blockAbort = true;
    ControlledConnection connection = new ControlledConnection(timeout);
    KataGoAnalysisWebSocketTransport transport =
        new KataGoAnalysisWebSocketTransport(
            "ws://127.0.0.1:12345", new FakeHttpClient(socket, connection));
    AtomicReference<CompletableFuture<Void>> settled = new AtomicReference<>();
    AtomicReference<Throwable> startupFailure = new AtomicReference<>();
    AtomicReference<Boolean> interruptRestored = new AtomicReference<>();
    Thread startup = new Thread(() -> {
      try {
        transport.start(settled::set);
      } catch (Throwable failure) {
        startupFailure.set(failure);
        interruptRestored.set(Thread.currentThread().isInterrupted());
      }
    }, "abandoned-websocket-startup");
    Thread completion = new Thread(() -> {
      socket.listener.onOpen(socket);
      connection.complete(socket);
    }, "abandoned-websocket-completion");
    startup.setDaemon(true);
    completion.setDaemon(true);
    try {
      startup.start();
      assertTrue(connection.waitEntered.await(2, TimeUnit.SECONDS));
      if (!timeout) startup.interrupt();
      startup.join(2_000);
      assertFalse(startup.isAlive(), "the original startup wait must retain its failure boundary");
      assertInstanceOf(IOException.class, startupFailure.get());
      assertEquals(!timeout, interruptRestored.get());
      assertFalse(connection.isDone(), "wait failure must not discard the raw connection result");
      assertNotNull(settled.get());
      assertFalse(settled.get().isDone(), "pending connection is still owned after start returns");

      completion.start();
      assertTrue(socket.abortEntered.await(2, TimeUnit.SECONDS));
      assertFalse(settled.get().isDone(), "logical rejection is not physical cleanup completion");
      assertFalse(transport.isOpen());
      socket.allowAbort.countDown();
      completion.join(2_000);
      assertFalse(completion.isAlive());
      settled.get().get(2, TimeUnit.SECONDS);
      assertEquals(1, socket.abortCount);
      assertTrue(socket.isInputClosed());
      assertTrue(socket.isOutputClosed());
      transport.abort();
      transport.close();
      assertEquals(1, socket.abortCount);
      assertEof(transport.stdout());
      assertEof(transport.stderr());
    } finally {
      socket.allowAbort.countDown();
      transport.abort();
      connection.complete(socket);
      startup.interrupt();
      startup.join(2_000);
      completion.join(2_000);
    }
  }

  @Test
  void connectionFailureFinishesStartupOwnershipWithoutClaimingCleanupFailure() throws Exception {
    FakeWebSocket socket = new FakeWebSocket();
    CompletableFuture<WebSocket> connection =
        CompletableFuture.failedFuture(new IOException("handshake failed"));
    KataGoAnalysisWebSocketTransport transport =
        new KataGoAnalysisWebSocketTransport(
            "ws://127.0.0.1:12345", new FakeHttpClient(socket, connection));
    AtomicReference<CompletableFuture<Void>> settled = new AtomicReference<>();
    assertThrows(IOException.class, () -> transport.start(settled::set));
    settled.get().get(2, TimeUnit.SECONDS);
    assertEquals(0, socket.abortCount, "no socket was returned by the failed connection");
    assertFalse(transport.isOpen());
    assertEof(transport.stdout());
    assertEof(transport.stderr());
  }

  @Test
  void lateSocketAbortFailureKeepsStartupOwnershipExceptional() throws Exception {
    FakeWebSocket socket = new FakeWebSocket();
    ControlledConnection connection = new ControlledConnection(true);
    KataGoAnalysisWebSocketTransport transport =
        new KataGoAnalysisWebSocketTransport(
            "ws://127.0.0.1:12345", new FakeHttpClient(socket, connection));
    AtomicReference<CompletableFuture<Void>> settled = new AtomicReference<>();
    assertThrows(IOException.class, () -> transport.start(settled::set));
    assertFalse(settled.get().isDone());
    socket.abortFailure = new IllegalStateException("abort failed");
    connection.complete(socket);
    CompletionException failure = assertThrows(CompletionException.class, settled.get()::join);
    assertSame(socket.abortFailure, failure.getCause());
    assertEquals(1, socket.abortCount);
    assertFalse(socket.isInputClosed(), "cleanup failure must not claim physical closure");
    assertFalse(transport.isOpen());
  }

  @Test
  void timeoutAfterPublicationKeepsAbortFailureInStartupCompletion() throws Exception {
    FakeWebSocket socket = new FakeWebSocket();
    socket.abortFailure = new IllegalStateException("abort failed after publication");
    ControlledConnection connection = new ControlledConnection(true);
    // The get deadline has expired, but raw completion wins the race before its catch runs.
    connection.beforeTimeout = () -> connection.complete(socket);
    KataGoAnalysisWebSocketTransport transport =
        new KataGoAnalysisWebSocketTransport(
            "ws://127.0.0.1:12345", new FakeHttpClient(socket, connection));
    AtomicReference<CompletableFuture<Void>> settled = new AtomicReference<>();
    assertThrows(IOException.class, () -> transport.start(settled::set));
    CompletionException failure = assertThrows(CompletionException.class, settled.get()::join);
    assertSame(socket.abortFailure, failure.getCause());
    assertEquals(1, socket.abortCount);
    assertFalse(transport.isOpen());
    assertEof(transport.stdout());
    assertEof(transport.stderr());
  }

  @Test
  void acceptedSocketAbortFailureReachesTheOwnerAndFinishesStreams() throws Exception {
    try (TransportHarness harness = TransportHarness.open()) {
      harness.webSocket.abortFailure = new IllegalStateException("abort failed");
      assertSame(harness.webSocket.abortFailure,
          assertThrows(IllegalStateException.class, harness.transport::abort));
      assertFalse(harness.transport.isOpen());
      assertEof(harness.transport.stdout());
      assertEof(harness.transport.stderr());
    }
  }

  /**
   * The peer runs on this thread, so nothing here depends on how fast threads get their turn. The
   * first connection of a JVM also loads and prepares the HTTP client, which has no time limit of
   * its own: only {@code start()} gives up, after 20 seconds. {@link #STARTUP_END_MILLIS} is far
   * beyond that and only keeps a startup that never gives up from hanging the tests.
   */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void closeDuringConnectAbortsTheLateSocketWithoutWaitingForThePeer(boolean hardAbort)
      throws Exception {
    AtomicReference<Throwable> startupFailure = new AtomicReference<>();
    try (ServerSocket server = new ServerSocket()) {
      server.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
      server.setSoTimeout(STARTUP_END_MILLIS);
      KataGoAnalysisWebSocketTransport transport =
          new KataGoAnalysisWebSocketTransport(
              new URI(
                      "ws", null, server.getInetAddress().getHostAddress(),
                      server.getLocalPort(), "/", null, null)
                  .toString());
      Thread startup =
          new Thread(
              () -> {
                // A startup that ends before it connects also ends the accept below, which then
                // reads the failure.
                try (server) {
                  try {
                    transport.start();
                  } catch (Throwable failure) {
                    startupFailure.set(failure);
                  }
                } catch (IOException closing) {
                  startupFailure.compareAndSet(null, closing);
                }
              },
              "late-websocket-startup");
      startup.setDaemon(true);
      startup.start();
      try (Socket peer = acceptUnlessStartupEnds(server, startupFailure)) {
        peer.setSoTimeout(STARTUP_END_MILLIS);
        String key = readWebSocketKey(peer);
        if (hardAbort) transport.abort(); else transport.close();
        assertTrue(startup.isAlive(), "handshake must still be pending when close is requested");
        String accept =
            Base64.getEncoder()
                .encodeToString(
                    MessageDigest.getInstance("SHA-1")
                        .digest(
                            (key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")
                                .getBytes(StandardCharsets.ISO_8859_1)));
        peer.getOutputStream()
            .write(
                ("HTTP/1.1 101 Switching Protocols\r\n"
                        + "Upgrade: websocket\r\n"
                        + "Connection: Upgrade\r\n"
                        + "Sec-WebSocket-Accept: "
                        + accept
                        + "\r\n\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1));
        startup.join(STARTUP_END_MILLIS);
        assertFalse(startup.isAlive(), "startup outlived its own time limit");
        assertInstanceOf(IOException.class, startupFailure.get());
        // Its own time limit would end it with a TimeoutException instead.
        assertInstanceOf(
            ExecutionException.class,
            startupFailure.get().getCause(),
            "the late connection must end the cancelled startup");
        // Deliberately never answer a close frame. Only actual EOF or reset proves that the client
        // has released the late connection. It did so before startup ended, so it is there already.
        peer.setSoTimeout(2_000);
        try {
          while (peer.getInputStream().read() != -1) {}
        } catch (SocketTimeoutException connected) {
          throw new AssertionError(
              "startup finished while its uncooperative late-connected peer remained connected",
              connected);
        } catch (SocketException reset) {
          // A hard abort may reset the TCP connection instead of sending FIN.
        }
        assertFalse(transport.isOpen());
        assertEof(transport.stdout());
        assertEof(transport.stderr());
      } finally {
        transport.abort();
        server.close();
        startup.join(2_000);
      }
    }
  }

  private static Socket acceptUnlessStartupEnds(
      ServerSocket server, AtomicReference<Throwable> startupFailure) throws IOException {
    try {
      return server.accept();
    } catch (SocketException closed) {
      throw new AssertionError("startup ended before it connected", startupFailure.get());
    }
  }

  private static String readWebSocketKey(Socket peer) throws IOException {
    BufferedReader headers =
        new BufferedReader(
            new InputStreamReader(peer.getInputStream(), StandardCharsets.ISO_8859_1));
    String key = null;
    for (String line; (line = headers.readLine()) != null && !line.isEmpty(); ) {
      if (line.toLowerCase(Locale.ROOT).startsWith("sec-websocket-key:")) {
        key = line.substring(line.indexOf(':') + 1).trim();
      }
    }
    assertNotNull(key, "client did not send a WebSocket handshake");
    return key;
  }

  @Test
  void convertsKataGoAnalysisJsonToGtpInfoLine() {
    JSONObject response = new JSONObject();
    response.put(
        "moveInfos",
        new JSONArray()
            .put(
                new JSONObject()
                    .put("move", "Q16")
                    .put("visits", 42)
                    .put("winrate", 0.62)
                    .put("scoreLead", 3.5)
                    .put("prior", 0.12)
                    .put("order", 0)
                    .put("pv", new JSONArray().put("Q16").put("D4"))));

    String line = KataGoAnalysisWebSocketTransport.toGtpInfoLine(response);

    assertEquals(
        "info move Q16 visits 42 winrate 0.620000 scoreLead 3.500000 prior 0.120000 order 0 pv Q16 D4",
        line);
  }

  @Test
  void includesOwnershipValuesWhenPresent() {
    JSONObject response = new JSONObject();
    response.put(
        "moveInfos", new JSONArray().put(new JSONObject().put("move", "pass").put("visits", 1)));
    response.put("ownership", new JSONArray().put(0.25).put(-0.5));

    String line = KataGoAnalysisWebSocketTransport.toGtpInfoLine(response);

    assertTrue(line.startsWith("info move pass visits 1 order 0 ownership "));
    assertTrue(line.contains("0.250000 -0.500000"));
  }

  @Test
  void reportsKataGoCompatibleHandshakeForLizzieStartup() throws Exception {
    KataGoAnalysisWebSocketTransport transport =
        new KataGoAnalysisWebSocketTransport("ws://127.0.0.1:1");

    assertEquals("= KataGo\n\n", sendGtp(transport, "name"));
    assertEquals("= 1.18.2+kg-next-analysis-adapter\n\n", sendGtp(transport, "version"));

    String commands = sendGtp(transport, "list_commands");
    assertTrue(commands.contains("kata-analyze"));
    assertTrue(commands.contains("kata-get-param"));
    assertTrue(commands.contains("\nkata-get-param-state\n"));
    assertTrue(commands.contains("\nkata-set-params\n"));
    assertTrue(commands.contains("kata-get-rules"));
    assertTrue(commands.contains("set_position"));
    assertTrue(commands.contains("loadsgf"));
    assertFalse(commands.contains("gogui-setup_player"));

    assertEquals("= 0.0\n\n", sendGtp(transport, "kata-get-param playoutDoublingAdvantage"));
    assertEquals("= 0.04\n\n", sendGtp(transport, "kata-get-param analysisWideRootNoise"));
    String rules = sendGtp(transport, "kata-get-rules");
    assertTrue(rules.contains("\"scoring\":\"AREA\""));
    assertTrue(rules.contains("\"ko\":\"SIMPLE\""));
    assertTrue(rules.contains("\"friendlyPassOk\":true"));
  }

  @Test
  void advertisesOnlySupportedWebSocketTimeCommands() throws Exception {
    KataGoAnalysisWebSocketTransport transport =
        new KataGoAnalysisWebSocketTransport("ws://127.0.0.1:1");

    String commands = sendGtp(transport, "list_commands");

    assertTrue(commands.contains("\nkata-list_time_settings\n"));
    assertTrue(commands.contains("\nkata-time_settings\n"));
    assertFalse(commands.contains("\ntime_settings\n"));
    assertFalse(commands.contains("\ntime_left\n"));
    assertEquals("=71 none\n\n", sendGtp(transport, "71 kata-list_time_settings"));
  }

  @Test
  void noneClockModeKeepsIndependentFixedMoveTime() throws Exception {
    KataGoAnalysisWebSocketTransport transport =
        new KataGoAnalysisWebSocketTransport("ws://127.0.0.1:1");

    assertEquals("=\n\n", sendGtp(transport, "kata-set-param maxTime 2.5"));

    assertEquals("=72\n\n", sendGtp(transport, "72 kata-time_settings none"));
    assertEquals("=73 2.5\n\n", sendGtp(transport, "73 kata-get-param maxTime"));
  }

  @Test
  void rejectsUnsupportedClockCommandsWithIdsWithoutChangingMoveLimits() throws Exception {
    KataGoAnalysisWebSocketTransport transport =
        new KataGoAnalysisWebSocketTransport("ws://127.0.0.1:1");
    assertEquals("=\n\n", sendGtp(transport, "kata-set-param maxTime 3.5"));
    assertEquals("=\n\n", sendGtp(transport, "kata-set-param maxVisits 777"));

    assertEquals(
        "?74 websocket analysis adapter supports only kata-time_settings none\n\n",
        sendGtp(transport, "74 kata-time_settings absolute 60"));
    assertEquals(
        "?75 time_settings unsupported by websocket analysis adapter\n\n",
        sendGtp(transport, "75 time_settings 60 10 1"));
    assertEquals(
        "?76 time_left unsupported by websocket analysis adapter\n\n",
        sendGtp(transport, "76 time_left B 30 1"));
    assertEquals(
        "?77 websocket analysis adapter supports only kata-time_settings none\n\n",
        sendGtp(transport, "77 kata-time_settings"));

    assertEquals("= 3.5\n\n", sendGtp(transport, "kata-get-param maxTime"));
    assertEquals("= 777\n\n", sendGtp(transport, "kata-get-param maxVisits"));
  }

  @Test
  void moveSearchLimitsRoundTripAndResetToAdapterBaselines() throws Exception {
    KataGoAnalysisWebSocketTransport transport =
        new KataGoAnalysisWebSocketTransport("ws://127.0.0.1:1");

    assertEquals("= 1.0E20\n\n", sendGtp(transport, "kata-get-param maxTime"));
    assertEquals("= 256\n\n", sendGtp(transport, "kata-get-param maxVisits"));

    assertEquals("=31\n\n", sendGtp(transport, "31 kata-set-param maxTime 2.5"));
    assertEquals("=32 2.5\n\n", sendGtp(transport, "32 kata-get-param maxTime"));
    assertEquals("=33\n\n", sendGtp(transport, "33 kata-set-param maxVisits 4096"));
    assertEquals("=34 4096\n\n", sendGtp(transport, "34 kata-get-param maxVisits"));

    assertEquals("=35\n\n", sendGtp(transport, "35 kata-set-param maxTime"));
    assertEquals("=36 1.0E20\n\n", sendGtp(transport, "36 kata-get-param maxTime"));
    assertEquals("=37\n\n", sendGtp(transport, "37 kata-set-param maxVisits"));
    assertEquals("=38 256\n\n", sendGtp(transport, "38 kata-get-param maxVisits"));
  }

  @Test
  void rejectsInvalidParameterUpdatesWithoutChangingEffectiveValues() throws Exception {
    KataGoAnalysisWebSocketTransport transport =
        new KataGoAnalysisWebSocketTransport("ws://127.0.0.1:1");

    assertEquals("=\n\n", sendGtp(transport, "kata-set-param maxTime 12.5"));
    assertTrue(sendGtp(transport, "41 kata-set-param maxTime NaN").startsWith("?41 "));
    assertTrue(sendGtp(transport, "42 kata-set-param maxTime Infinity").startsWith("?42 "));
    assertTrue(sendGtp(transport, "43 kata-set-param maxTime -1").startsWith("?43 "));
    assertTrue(sendGtp(transport, "44 kata-set-param maxTime 1.1e20").startsWith("?44 "));
    assertTrue(sendGtp(transport, "45 kata-set-param maxTime nope").startsWith("?45 "));
    assertEquals("= 12.5\n\n", sendGtp(transport, "kata-get-param maxTime"));

    assertEquals("=\n\n", sendGtp(transport, "kata-set-param maxVisits 99"));
    assertTrue(sendGtp(transport, "51 kata-set-param maxVisits 0").startsWith("?51 "));
    assertTrue(sendGtp(transport, "52 kata-set-param maxVisits 1.5").startsWith("?52 "));
    assertTrue(
        sendGtp(transport, "53 kata-set-param maxVisits 1125899906842625").startsWith("?53 "));
    assertTrue(sendGtp(transport, "54 kata-set-param maxVisits nope").startsWith("?54 "));
    assertEquals("= 99\n\n", sendGtp(transport, "kata-get-param maxVisits"));
  }

  @Test
  void acceptsInclusiveNumericParameterBoundaries() throws Exception {
    KataGoAnalysisWebSocketTransport transport =
        new KataGoAnalysisWebSocketTransport("ws://127.0.0.1:1");

    String[][] acceptedValues = {
      {"maxTime", "0", "0.0"},
      {"maxTime", "1e20", "1.0E20"},
      {"maxVisits", "1", "1"},
      {"maxVisits", "1125899906842624", "1125899906842624"},
      {"playoutDoublingAdvantage", "-3", "-3.0"},
      {"playoutDoublingAdvantage", "3", "3.0"},
      {"analysisWideRootNoise", "0", "0.0"},
      {"analysisWideRootNoise", "5", "5.0"}
    };
    for (String[] accepted : acceptedValues) {
      assertEquals(
          "=\n\n", sendGtp(transport, "kata-set-param " + accepted[0] + " " + accepted[1]));
      assertEquals(
          "= " + accepted[2] + "\n\n", sendGtp(transport, "kata-get-param " + accepted[0]));
    }
  }

  @Test
  void queryCustomizationParametersRoundTripAndUnsupportedParametersFail() throws Exception {
    KataGoAnalysisWebSocketTransport transport =
        new KataGoAnalysisWebSocketTransport("ws://127.0.0.1:1");

    assertEquals("=61\n\n", sendGtp(transport, "61 kata-set-param playoutDoublingAdvantage -2.5"));
    assertEquals("=62 -2.5\n\n", sendGtp(transport, "62 kata-get-param playoutDoublingAdvantage"));
    assertEquals("=63\n\n", sendGtp(transport, "63 kata-set-param analysisWideRootNoise 1.25"));
    assertEquals("=64 1.25\n\n", sendGtp(transport, "64 kata-get-param analysisWideRootNoise"));

    assertTrue(
        sendGtp(transport, "65 kata-set-param playoutDoublingAdvantage 3.1").startsWith("?65 "));
    assertTrue(
        sendGtp(transport, "66 kata-set-param analysisWideRootNoise -0.1").startsWith("?66 "));
    assertEquals("= -2.5\n\n", sendGtp(transport, "kata-get-param playoutDoublingAdvantage"));
    assertEquals("= 1.25\n\n", sendGtp(transport, "kata-get-param analysisWideRootNoise"));

    assertTrue(sendGtp(transport, "67 kata-get-param ponderingEnabled").startsWith("?67 "));
    assertTrue(sendGtp(transport, "68 kata-set-param ponderingEnabled true").startsWith("?68 "));
    assertTrue(sendGtp(transport, "69 kata-get-param unsupported").startsWith("?69 "));
    assertTrue(sendGtp(transport, "70 kata-set-param unsupported 1").startsWith("?70 "));
  }

  @Test
  void parameterStatesRestoreExactValuesIntoAnalysisQueries() throws Exception {
    try (TransportHarness harness = TransportHarness.open()) {
      double originalPda = -1.2345678901234567;
      double originalNoise = 0.12345678901234568;
      assertEquals(
          "=\n\n",
          sendGtp(harness.transport, "kata-set-param playoutDoublingAdvantage " + originalPda));
      assertEquals(
          "=\n\n",
          sendGtp(harness.transport, "kata-set-param analysisWideRootNoise " + originalNoise));
      JSONObject pdaState = parameterState(harness.transport, "playoutDoublingAdvantage");
      JSONObject noiseState = parameterState(harness.transport, "analysisWideRootNoise");
      assertEquals(originalPda, pdaState.getDouble("value"));
      assertEquals(Double.toString(originalPda), pdaState.getString("configuredValue"));
      assertEquals(originalNoise, noiseState.getDouble("value"));
      assertEquals(Double.toString(originalNoise), noiseState.getString("configuredValue"));

      assertEquals(
          "=\n\n", sendGtp(harness.transport, "kata-set-param playoutDoublingAdvantage 2"));
      assertEquals(
          "=\n\n", sendGtp(harness.transport, "kata-set-param analysisWideRootNoise 0"));
      JSONObject restore =
          new JSONObject()
              .put("playoutDoublingAdvantage", pdaState.getString("configuredValue"))
              .put("analysisWideRootNoise", noiseState.getString("configuredValue"));
      assertEquals("=81\n\n", sendGtp(harness.transport, "81 kata-set-params " + restore));
      assertTrue(pdaState.similar(parameterState(harness.transport, "playoutDoublingAdvantage")));
      assertTrue(noiseState.similar(parameterState(harness.transport, "analysisWideRootNoise")));

      writeGtp(harness.transport, "82 kata-analyze B 10");
      JSONObject analysis = harness.webSocket.sentJson(0);
      assertEquals(originalPda, playoutDoublingAdvantage(analysis));
      assertEquals(
          originalNoise, analysis.getJSONObject("overrideSettings").getDouble("wideRootNoise"));
    }
  }

  @Test
  void parameterStatesUseCanonicalNumericConfigurationForAdapterDefaults() throws Exception {
    KataGoAnalysisWebSocketTransport transport =
        new KataGoAnalysisWebSocketTransport("ws://127.0.0.1:1");

    JSONObject pda = parameterState(transport, "playoutDoublingAdvantage");
    JSONObject noise = parameterState(transport, "analysisWideRootNoise");
    assertEquals(0.0, pda.getDouble("value"));
    assertEquals("0.0", pda.getString("configuredValue"));
    assertEquals(0.04, noise.getDouble("value"));
    assertEquals("0.04", noise.getString("configuredValue"));

    assertEquals("=\n\n", sendGtp(transport, "kata-set-param analysisWideRootNoise 1e-300"));
    JSONObject tinyNoise = parameterState(transport, "analysisWideRootNoise");
    assertEquals(1e-300, tinyNoise.getDouble("value"));
    assertEquals("1.0E-300", tinyNoise.getString("configuredValue"));
    assertEquals(
        "=\n\n",
        sendGtp(
            transport,
            "kata-set-params "
                + new JSONObject().put("analysisWideRootNoise", tinyNoise.get("configuredValue"))));
    assertTrue(tinyNoise.similar(parameterState(transport, "analysisWideRootNoise")));
  }

  @Test
  void rejectsMalformedOrUnsupportedParameterStateRequestsWithResponseIds() throws Exception {
    KataGoAnalysisWebSocketTransport transport =
        new KataGoAnalysisWebSocketTransport("ws://127.0.0.1:1");

    for (String arguments :
        List.of("", "playoutDoublingAdvantage extra", "maxTime", "unsupported")) {
      assertTrue(
          sendGtp(transport, "83 kata-get-param-state " + arguments).startsWith("?83 "),
          arguments);
    }
    assertEquals("= 0.0\n\n", sendGtp(transport, "kata-get-param playoutDoublingAdvantage"));
    assertEquals("= 0.04\n\n", sendGtp(transport, "kata-get-param analysisWideRootNoise"));
  }

  @Test
  void batchParameterUpdatesCommitTogetherAndCanResetAdapterBaselines() throws Exception {
    KataGoAnalysisWebSocketTransport transport =
        new KataGoAnalysisWebSocketTransport("ws://127.0.0.1:1");
    JSONObject values =
        new JSONObject()
            .put("maxTime", 0.75)
            .put("maxVisits", "321")
            .put("playoutDoublingAdvantage", "-1.5")
            .put("analysisWideRootNoise", 0.5);
    assertEquals("=84\n\n", sendGtp(transport, "84 kata-set-params " + values));

    JSONObject genmove = transport.buildAnalysisQuery("move", true, false, 50, "B");
    JSONObject analysis = transport.buildAnalysisQuery("analysis", false, false, 50, "B");
    assertEquals(0.75, genmove.getJSONObject("overrideSettings").getDouble("maxTime"));
    assertEquals(321, genmove.getInt("maxVisits"));
    assertEquals(-1.5, playoutDoublingAdvantage(genmove));
    assertEquals(0.5, analysis.getJSONObject("overrideSettings").getDouble("wideRootNoise"));

    JSONObject reset = new JSONObject();
    for (String param : values.keySet()) {
      reset.put(param, "");
    }
    assertEquals("=85\n\n", sendGtp(transport, "85 kata-set-params " + reset));
    assertEquals("= 1.0E20\n\n", sendGtp(transport, "kata-get-param maxTime"));
    assertEquals("= 256\n\n", sendGtp(transport, "kata-get-param maxVisits"));
    assertEquals("= 0.0\n\n", sendGtp(transport, "kata-get-param playoutDoublingAdvantage"));
    assertEquals("= 0.04\n\n", sendGtp(transport, "kata-get-param analysisWideRootNoise"));
    assertTrue(sendGtp(transport, "kata-set-param playoutDoublingAdvantage").startsWith("? "));
    assertTrue(sendGtp(transport, "kata-set-param analysisWideRootNoise").startsWith("? "));
  }

  @Test
  void rejectedBatchDoesNotPartiallyUpdateAnyQueryParameter() throws Exception {
    KataGoAnalysisWebSocketTransport transport =
        new KataGoAnalysisWebSocketTransport("ws://127.0.0.1:1");
    JSONObject initial =
        new JSONObject()
            .put("maxTime", 2.5)
            .put("maxVisits", 777)
            .put("playoutDoublingAdvantage", -1.5)
            .put("analysisWideRootNoise", 0.5);
    assertEquals("=\n\n", sendGtp(transport, "kata-set-params " + initial));
    JSONObject beforeMove = transport.buildAnalysisQuery("move", true, false, 50, "B");
    JSONObject beforeAnalysis = transport.buildAnalysisQuery("analysis", false, false, 50, "B");
    String[] invalidEntries = {
      "\"unsupported\":1",
      "\"analysisWideRootNoise\":-1",
      "\"playoutDoublingAdvantage\":\"NaN\"",
      "\"playoutDoublingAdvantage\":\"Infinity\"",
      "\"maxTime\":null",
      "\"maxTime\":true",
      "\"maxTime\":{}",
      "\"maxVisits\":1.5",
      "\"maxVisits\":0",
      "\"maxVisits\":1125899906842625"
    };
    for (String invalid : invalidEntries) {
      JSONObject update =
          new JSONObject()
              .put("playoutDoublingAdvantage", 2)
              .put("analysisWideRootNoise", 1)
              .put("maxTime", 1)
              .put("maxVisits", 10);
      JSONObject invalidEntry = new JSONObject("{" + invalid + "}");
      for (String param : invalidEntry.keySet()) {
        update.put(param, invalidEntry.get(param));
      }
      assertTrue(
          sendGtp(transport, "86 kata-set-params " + update)
              .startsWith("?86 "),
          invalid);
      assertTrue(
          beforeMove.similar(transport.buildAnalysisQuery("move", true, false, 50, "B")), invalid);
      assertTrue(
          beforeAnalysis.similar(transport.buildAnalysisQuery("analysis", false, false, 50, "B")),
          invalid);
    }
  }

  @Test
  void malformedBatchJsonDoesNotChangeParameters() throws Exception {
    KataGoAnalysisWebSocketTransport transport =
        new KataGoAnalysisWebSocketTransport("ws://127.0.0.1:1");
    assertEquals("=\n\n", sendGtp(transport, "kata-set-param playoutDoublingAdvantage 1.5"));

    for (String body : List.of("", "[]", "{", "{\"maxTime\":}", "{} trailing")) {
      assertTrue(sendGtp(transport, "87 kata-set-params " + body).startsWith("?87 "), body);
      assertEquals("= 1.5\n\n", sendGtp(transport, "kata-get-param playoutDoublingAdvantage"));
    }
  }

  @Test
  void moveProducingQueriesUseEffectiveMoveSearchLimits() throws Exception {
    try (TransportHarness harness = TransportHarness.open()) {
      assertEquals("=\n\n", sendGtp(harness.transport, "kata-set-param maxTime 0.75"));
      assertEquals("=\n\n", sendGtp(harness.transport, "kata-set-param maxVisits 321"));
      assertEquals(
          "=\n\n", sendGtp(harness.transport, "kata-set-param playoutDoublingAdvantage 1.5"));
      assertEquals("=\n\n", sendGtp(harness.transport, "kata-set-param analysisWideRootNoise 2.0"));

      writeGtp(harness.transport, "genmove B");
      JSONObject genmove = harness.webSocket.sentJson(0);
      assertEquals(321L, genmove.getLong("maxVisits"));
      assertFalse(genmove.has("maxTime"));
      assertEquals(0.75, genmove.getJSONObject("overrideSettings").getDouble("maxTime"));
      assertEquals(1.5, playoutDoublingAdvantage(genmove));
      assertFalse(genmove.getJSONObject("overrideSettings").has("wideRootNoise"));

      harness.webSocket.emit(
          analysisResponse(genmove.getString("id"), false, "D4", genmove.getInt("maxVisits")));
      readAvailable(harness.transport.stdout());

      writeGtp(harness.transport, "kata-genmove_analyze W 50");
      JSONObject analyzedGenmove = harness.webSocket.sentJson(1);
      assertEquals(321L, analyzedGenmove.getLong("maxVisits"));
      assertFalse(analyzedGenmove.has("maxTime"));
      assertEquals(0.75, analyzedGenmove.getJSONObject("overrideSettings").getDouble("maxTime"));
      assertEquals(1.5, playoutDoublingAdvantage(analyzedGenmove));
      assertFalse(analyzedGenmove.getJSONObject("overrideSettings").has("wideRootNoise"));
    }
  }

  @Test
  void continuousAnalysisKeepsItsExistingLimitAndUsesOnlySharedCustomizations() throws Exception {
    try (TransportHarness harness = TransportHarness.open()) {
      assertEquals("=\n\n", sendGtp(harness.transport, "kata-set-param maxTime 0.25"));
      assertEquals("=\n\n", sendGtp(harness.transport, "kata-set-param maxVisits 12"));
      assertEquals(
          "=\n\n", sendGtp(harness.transport, "kata-set-param playoutDoublingAdvantage -1.5"));
      assertEquals("=\n\n", sendGtp(harness.transport, "kata-set-param analysisWideRootNoise 0.5"));

      writeGtp(harness.transport, "kata-analyze B 10");
      JSONObject analysis = harness.webSocket.sentJson(0);

      assertEquals(10_000_000, analysis.getInt("maxVisits"));
      assertFalse(analysis.has("maxTime"));
      assertFalse(analysis.getJSONObject("overrideSettings").has("maxTime"));
      assertEquals(-1.5, playoutDoublingAdvantage(analysis));
      assertEquals(0.5, analysis.getJSONObject("overrideSettings").getDouble("wideRootNoise"));
    }
  }

  @Test
  void setPositionBuildsStaticInitialStonesAndKeepsLaterMovesSeparate() throws Exception {
    KataGoAnalysisWebSocketTransport transport =
        new KataGoAnalysisWebSocketTransport("ws://127.0.0.1:1");

    assertEquals("=\n\n", sendGtp(transport, "set_position B A3 W C3"));
    assertEquals("=\n\n", sendGtp(transport, "play W pass"));

    JSONObject query = transport.buildAnalysisQuery("test", false, false, 50, "B");
    assertEquals(
        java.util.List.of(java.util.List.of("B", "A3"), java.util.List.of("W", "C3")),
        query.getJSONArray("initialStones").toList());
    assertEquals(
        java.util.List.of(java.util.List.of("W", "pass")), query.getJSONArray("moves").toList());
    assertEquals(java.util.List.of(1), query.getJSONArray("analyzeTurns").toList());
    assertEquals("W", query.getString("initialPlayer"));
  }

  @Test
  void playBlackPassAfterSetPositionLeavesWhiteToPlay() throws Exception {
    KataGoAnalysisWebSocketTransport transport =
        new KataGoAnalysisWebSocketTransport("ws://127.0.0.1:1");

    assertEquals("=\n\n", sendGtp(transport, "set_position B A3 W C3"));
    assertEquals("=\n\n", sendGtp(transport, "play B pass"));

    JSONObject query = transport.buildAnalysisQuery("test", false, false, 50, "B");
    assertEquals(
        java.util.List.of(java.util.List.of("B", "A3"), java.util.List.of("W", "C3")),
        query.getJSONArray("initialStones").toList());
    assertEquals(
        java.util.List.of(java.util.List.of("B", "pass")), query.getJSONArray("moves").toList());
    assertEquals("B", query.getString("initialPlayer"));
  }

  @Test
  void advertisesPlayerToMoveNextToSetPosition() throws Exception {
    KataGoAnalysisWebSocketTransport transport =
        new KataGoAnalysisWebSocketTransport("ws://127.0.0.1:1");

    String commands = sendGtp(transport, "list_commands");

    assertTrue(commands.contains("\nset_position\nkg-set-player-to-move\nloadsgf\n"), commands);
  }

  @ParameterizedTest
  @ValueSource(strings = {"W", "w", "white", "WHITE", "White"})
  void playerToMoveGivesWhiteTheFirstSearchOfAStaticPosition(String color) throws Exception {
    KataGoAnalysisWebSocketTransport transport =
        new KataGoAnalysisWebSocketTransport("ws://127.0.0.1:1");

    assertEquals("=\n\n", sendGtp(transport, "set_position B A3 W C3"));
    assertEquals("=7\n\n", sendGtp(transport, "7 kg-set-player-to-move " + color));

    JSONObject query = transport.buildAnalysisQuery("test", false, false, 50, "B");
    assertEquals(
        java.util.List.of(java.util.List.of("B", "A3"), java.util.List.of("W", "C3")),
        query.getJSONArray("initialStones").toList());
    assertEquals(java.util.List.of(), query.getJSONArray("moves").toList());
    assertEquals("W", query.getString("initialPlayer"));
  }

  @Test
  void colorlessAnalysisAfterPlayerToMoveSearchesForWhite() throws Exception {
    try (TransportHarness harness = TransportHarness.open()) {
      assertEquals("=\n\n", sendGtp(harness.transport, "set_position B A3 W C3"));
      assertEquals("=\n\n", sendGtp(harness.transport, "kg-set-player-to-move W"));

      writeGtp(harness.transport, "8 kata-analyze 10");
      assertEquals("=8\n", readAvailable(harness.transport.stdout()));

      JSONObject query = harness.webSocket.sentJson(0);
      assertEquals("W", query.getString("initialPlayer"));
      assertEquals(java.util.List.of(), query.getJSONArray("moves").toList());
      assertEquals(
          "WHITE", query.getJSONObject("overrideSettings").getString("reportAnalysisWinratesAs"));
    }
  }

  @Test
  void playerToMoveThatNamesTheCurrentPlayerChangesNothing() throws Exception {
    KataGoAnalysisWebSocketTransport transport =
        new KataGoAnalysisWebSocketTransport("ws://127.0.0.1:1");

    assertEquals("=\n\n", sendGtp(transport, "set_position B A3 W C3"));
    assertEquals("=\n\n", sendGtp(transport, "kg-set-player-to-move black"));

    // Black already moves first after set_position, so the search color still decides the turn as
    // it did before the command; the fork likewise leaves its state untouched.
    assertEquals(
        "W", transport.buildAnalysisQuery("test", false, false, 50, "W").getString("initialPlayer"));
  }

  @Test
  void playerToMoveReplacesTheTurnALoadedSnapshotNamed() throws Exception {
    KataGoAnalysisWebSocketTransport transport =
        new KataGoAnalysisWebSocketTransport("ws://127.0.0.1:1");
    Path snapshot = Files.createTempFile("remote-player-to-move-", ".sgf");
    try {
      Files.writeString(snapshot, "(;FF[4]GM[1]CA[UTF-8]SZ[9]KM[6.5]PL[W]AB[aa]AW[cb])");
      assertEquals("=\n\n", sendGtp(transport, "loadsgf " + snapshot));

      assertEquals("=\n\n", sendGtp(transport, "kg-set-player-to-move B"));

      assertEquals(
          "B",
          transport.buildAnalysisQuery("test", false, false, 50, "W").getString("initialPlayer"));
    } finally {
      Files.deleteIfExists(snapshot);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "bogus", "bl", "pass", "B W", " W", "W  B"})
  void playerToMoveRejectsWhatTheForkRejectsAndKeepsTheTurn(String arguments) throws Exception {
    KataGoAnalysisWebSocketTransport transport =
        new KataGoAnalysisWebSocketTransport("ws://127.0.0.1:1");
    assertEquals("=\n\n", sendGtp(transport, "set_position B A3 W C3"));

    String command = "kg-set-player-to-move" + (arguments.isEmpty() ? "" : " " + arguments);
    assertEquals(
        "?9 Expected one argument, the color to move, but got '" + arguments + "'\n\n",
        sendGtp(transport, "9 " + command));

    assertEquals(
        "B", transport.buildAnalysisQuery("test", false, false, 50, "B").getString("initialPlayer"));
  }

  @Test
  void playerToMoveIsRefusedOnceAMoveHasBeenPlayed() throws Exception {
    KataGoAnalysisWebSocketTransport transport =
        new KataGoAnalysisWebSocketTransport("ws://127.0.0.1:1");
    assertEquals("=\n\n", sendGtp(transport, "set_position B A3 W C3"));
    assertEquals("=\n\n", sendGtp(transport, "play B C1"));

    assertEquals(
        "? cannot set the player to move after a move has been played\n\n",
        sendGtp(transport, "kg-set-player-to-move W"));
    // As in the fork, a malformed argument is reported before the move history is looked at.
    assertEquals(
        "? Expected one argument, the color to move, but got 'X'\n\n",
        sendGtp(transport, "kg-set-player-to-move X"));

    JSONObject query = transport.buildAnalysisQuery("test", false, false, 50, "W");
    assertEquals("B", query.getString("initialPlayer"));
    assertEquals(
        java.util.List.of(java.util.List.of("B", "C1")), query.getJSONArray("moves").toList());

    assertEquals("=\n\n", sendGtp(transport, "undo"));
    assertEquals("=\n\n", sendGtp(transport, "kg-set-player-to-move W"));
    assertEquals(
        "W", transport.buildAnalysisQuery("test", false, false, 50, "B").getString("initialPlayer"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"clear_board", "boardsize 9", "set_position B A3"})
  void positionResetsForgetThePlayerToMove(String reset) throws Exception {
    KataGoAnalysisWebSocketTransport transport =
        new KataGoAnalysisWebSocketTransport("ws://127.0.0.1:1");
    assertEquals("=\n\n", sendGtp(transport, "set_position B A3 W C3"));
    assertEquals("=\n\n", sendGtp(transport, "kg-set-player-to-move W"));

    assertEquals("=\n\n", sendGtp(transport, reset));

    assertEquals(
        "B", transport.buildAnalysisQuery("test", false, false, 50, "B").getString("initialPlayer"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "7 ", "7\t", "7"})
  void loadSgfRestoresGeneratedSnapshotIntoAnalysisQuery(String prefix) throws Exception {
    KataGoAnalysisWebSocketTransport transport =
        new KataGoAnalysisWebSocketTransport("ws://127.0.0.1:1");
    Path snapshot = Files.createTempFile("remote-한글 #snapshot-", ".sgf");
    try {
      Files.writeString(snapshot, "(;FF[4]GM[1]CA[UTF-8]SZ[9:13]KM[6.5]PL[W]AB[aa]AB[bc]AW[cb])");

      assertEquals(prefix.isEmpty() ? "=\n\n" : "=7\n\n",
          sendGtp(transport, prefix + "loadsgf " + snapshot));

      JSONObject query = transport.buildAnalysisQuery("test", false, false, 50, "B");
      assertEquals(9, query.getInt("boardXSize"));
      assertEquals(13, query.getInt("boardYSize"));
      assertEquals(6.5, query.getDouble("komi"));
      assertEquals(
          java.util.List.of(
              java.util.List.of("B", "A13"),
              java.util.List.of("B", "B11"),
              java.util.List.of("W", "C12")),
          query.getJSONArray("initialStones").toList());
      assertEquals(java.util.List.of(), query.getJSONArray("moves").toList());
      assertEquals("W", query.getString("initialPlayer"));
    } finally {
      Files.deleteIfExists(snapshot);
    }
  }

  @Test
  void loadSgfPreservesAUnicodeOnlyRelativeFilename() throws Exception {
    Path snapshot = Files.createTempFile(Path.of("."), "한글#", ".sgf");
    try (TransportHarness harness = TransportHarness.open()) {
      Files.writeString(snapshot, "(;FF[4]GM[1]CA[UTF-8]SZ[9]PL[B])");
      assertEquals("=7\n\n", sendGtp(harness.transport, "7loadsgf " + snapshot.getFileName()));
      assertEquals(9, harness.transport.buildAnalysisQuery("test", false, false, 50, "B")
          .getInt("boardXSize"));
    } finally {
      Files.deleteIfExists(snapshot);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"(;FF[4]GM[1]CA[UTF-8]SZ[19]PL[B]AB[aa];W[bb])",
      "(;FF[4]GM[1]CA[UTF-8]SZ[5:3]KM[5.5]PL[B]AB[db]AB[ec]AB[ca]AB[da]AW[ea]AW[eb])"})
  void rejectedLoadSgfLeavesPreviousPositionUntouched(String sgf) throws Exception {
    KataGoAnalysisWebSocketTransport transport =
        new KataGoAnalysisWebSocketTransport("ws://127.0.0.1:1");
    Path unsupported = Files.createTempFile("remote-unsupported-", ".sgf");
    try {
      assertEquals("=\n\n", sendGtp(transport, "set_position B A3"));
      Files.writeString(unsupported, sgf);

      String response = sendGtp(transport, "loadsgf " + unsupported);

      assertTrue(response.startsWith("?"));
      JSONObject query = transport.buildAnalysisQuery("test", false, false, 50, "W");
      assertEquals(19, query.getInt("boardXSize"));
      assertEquals(19, query.getInt("boardYSize"));
      assertEquals(
          java.util.List.of(java.util.List.of("B", "A3")),
          query.getJSONArray("initialStones").toList());
    } finally {
      Files.deleteIfExists(unsupported);
    }
  }

  @Test
  void unknownGtpCommandReturnsExplicitErrorWithResponseId() throws Exception {
    KataGoAnalysisWebSocketTransport transport =
        new KataGoAnalysisWebSocketTransport("ws://127.0.0.1:1");

    String response = sendGtp(transport, "42 unsupported-command");

    assertTrue(response.startsWith("?42 unknown command"));
    assertTrue(sendGtp(transport, "time_warp 1").startsWith("? unknown command"));
    assertTrue(sendGtp(transport, "gogui-setup_player W").startsWith("? unknown command"));
    assertTrue(
        sendGtp(transport, "kata-get-param unsupported").startsWith("? unknown parameter"));
  }

  @Test
  void rejectedSetPositionLeavesPreviousStaticPositionUntouched() throws Exception {
    KataGoAnalysisWebSocketTransport transport =
        new KataGoAnalysisWebSocketTransport("ws://127.0.0.1:1");
    assertEquals("=\n\n", sendGtp(transport, "set_position B A3"));

    String response = sendGtp(transport, "set_position B A3 W A3");

    assertTrue(response.startsWith("?"));
    JSONObject query = transport.buildAnalysisQuery("test", false, false, 50, "W");
    assertEquals(
        java.util.List.of(java.util.List.of("B", "A3")),
        query.getJSONArray("initialStones").toList());
    assertFalse(query.getJSONArray("initialStones").isEmpty());
  }

  @Test
  void zeroLibertySetPositionLeavesPreviousStaticPositionUntouched() throws Exception {
    KataGoAnalysisWebSocketTransport transport =
        new KataGoAnalysisWebSocketTransport("ws://127.0.0.1:1");
    assertEquals("=\n\n", sendGtp(transport, "boardsize 3"));
    assertEquals("=\n\n", sendGtp(transport, "set_position B A3"));

    String response = sendGtp(transport, "set_position B B2 W A2 W B1 W C2 W B3");

    assertTrue(response.startsWith("?"));
    JSONObject query = transport.buildAnalysisQuery("test", false, false, 50, "W");
    assertEquals(
        java.util.List.of(java.util.List.of("B", "A3")),
        query.getJSONArray("initialStones").toList());
  }

  @Test
  void kataGetRulesReturnsTheRulesSetThroughTheAdapter() throws Exception {
    KataGoAnalysisWebSocketTransport transport =
        new KataGoAnalysisWebSocketTransport("ws://127.0.0.1:1");
    String rules =
        "{\"ko\":\"SIMPLE\",\"scoring\":\"TERRITORY\",\"tax\":\"SEKI\",\"suicide\":false}";

    assertEquals("=\n\n", sendGtp(transport, "kata-set-rules " + rules));

    assertEquals("= " + rules + "\n\n", sendGtp(transport, "kata-get-rules"));
    JSONObject query = transport.buildAnalysisQuery("test", false, false, 50, "B");
    assertEquals("TERRITORY", query.getJSONObject("rules").getString("scoring"));
  }

  @Test
  void kataSetRulesAcceptsAllDocumentedShorthands() throws Exception {
    KataGoAnalysisWebSocketTransport transport =
        new KataGoAnalysisWebSocketTransport("ws://127.0.0.1:1");
    String[][] cases = {
      {"chinese", "\"ko\":\"SIMPLE\""},
      {"chinese-ogs", "\"ko\":\"POSITIONAL\""},
      {"chinese-kgs", "\"ko\":\"POSITIONAL\""},
      {"japanese", "\"scoring\":\"TERRITORY\""},
      {"korean", "\"scoring\":\"TERRITORY\""},
      {"stone-scoring", "\"tax\":\"ALL\""},
      {"aga", "\"whiteHandicapBonus\":\"N-1\""},
      {"bga", "\"whiteHandicapBonus\":\"N-1\""},
      {"new-zealand", "\"suicide\":true"},
      {"aga-button", "\"hasButton\":true"},
      {"tromp-taylor", "\"friendlyPassOk\":false"},
      {"goe", "\"ko\":\"POSITIONAL\""},
      {"nz", "\"ko\":\"SITUATIONAL\""}
    };

    for (String[] rulesCase : cases) {
      assertEquals("=\n\n", sendGtp(transport, "kata-set-rules " + rulesCase[0]));
      assertTrue(sendGtp(transport, "kata-get-rules").contains(rulesCase[1]), rulesCase[0]);
    }
  }

  @Test
  void connectNoticeOmitsCredentialsPathAndQueryWhilePreservingServerRequestTarget()
      throws Exception {
    AtomicReference<String> serverRequestTarget = new AtomicReference<>();
    CountDownLatch connectedLatch = new CountDownLatch(1);

    try (ServerSocket serverSocket = new ServerSocket()) {
      serverSocket.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
      int port = serverSocket.getLocalPort();

      Thread serverThread =
          new Thread(
              () -> {
                try (Socket socket = serverSocket.accept()) {
                  ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                  byte[] chunk = new byte[1024];
                  int read;
                  while ((read = socket.getInputStream().read(chunk)) != -1) {
                    buffer.write(chunk, 0, read);
                    byte[] bytes = buffer.toByteArray();
                    int headerEnd = findHeaderEnd(bytes);
                    if (headerEnd != -1) {
                      String headers = new String(bytes, 0, headerEnd, StandardCharsets.ISO_8859_1);
                      String[] lines = headers.split("\r\n");
                      if (lines.length > 0) {
                        String[] requestLine = lines[0].split(" ");
                        if (requestLine.length > 1) {
                          serverRequestTarget.set(requestLine[1]);
                        }
                      }
                      String key = "";
                      for (String line : lines) {
                        if (line.toLowerCase(Locale.ROOT).startsWith("sec-websocket-key:")) {
                          key = line.substring(line.indexOf(':') + 1).trim();
                          break;
                        }
                      }
                      String accept =
                          Base64.getEncoder()
                              .encodeToString(
                                  MessageDigest.getInstance("SHA-1")
                                      .digest(
                                          (key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")
                                              .getBytes(StandardCharsets.ISO_8859_1)));
                      String response =
                          "HTTP/1.1 101 Switching Protocols\r\n"
                              + "Upgrade: websocket\r\n"
                              + "Connection: Upgrade\r\n"
                              + "Sec-WebSocket-Accept: "
                              + accept
                              + "\r\n\r\n";
                      socket.getOutputStream().write(response.getBytes(StandardCharsets.ISO_8859_1));
                      socket.getOutputStream().flush();
                      connectedLatch.countDown();
                      try {
                        socket.getInputStream().read();
                      } catch (IOException ignored) {
                      }
                      break;
                    }
                  }
                } catch (Exception ignored) {
                }
              },
              "ws-test-server");
      serverThread.setDaemon(true);
      serverThread.start();

      String rawUrl =
          "ws://user:CANARY_REMOTE@"
              + InetAddress.getLoopbackAddress().getHostAddress()
              + ":"
              + port
              + "/custom-path?canary=query";
      KataGoAnalysisWebSocketTransport transport = new KataGoAnalysisWebSocketTransport(rawUrl);
      try {
        transport.start();
        assertTrue(
            connectedLatch.await(5, TimeUnit.SECONDS), "WebSocket handshake did not complete");

        BufferedReader reader =
            new BufferedReader(new InputStreamReader(transport.stderr(), StandardCharsets.UTF_8));
        String notice = reader.readLine();
        assertNotNull(notice, "Notice line expected on stderr");

        assertTrue(
            notice.contains(InetAddress.getLoopbackAddress().getHostAddress()),
            "Notice should retain endpoint host: " + notice);
        assertTrue(notice.contains(String.valueOf(port)), "Notice should retain port: " + notice);
        assertFalse(notice.contains("CANARY_REMOTE"), "Notice leaked password: " + notice);
        assertFalse(notice.contains("user"), "Notice leaked user: " + notice);
        assertFalse(notice.contains("custom-path"), "Notice leaked path: " + notice);
        assertFalse(notice.contains("canary=query"), "Notice leaked query: " + notice);

        assertEquals(
            "/custom-path?canary=query",
            serverRequestTarget.get(),
            "Server must receive original request target");
      } finally {
        transport.close();
      }
    }
  }

  private static String sendGtp(KataGoAnalysisWebSocketTransport transport, String command)
      throws Exception {
    OutputStream stdin = transport.stdin();
    stdin.write((command + "\n").getBytes(StandardCharsets.UTF_8));
    stdin.flush();
    InputStream stdout = transport.stdout();
    long deadline = System.currentTimeMillis() + 1000;
    while (stdout.available() == 0 && System.currentTimeMillis() < deadline) {
      Thread.sleep(10);
    }
    int available = stdout.available();
    assertTrue(available > 0, "no GTP response for " + command);
    byte[] buffer = new byte[available];
    int read = stdout.read(buffer);
    return new String(buffer, 0, read, StandardCharsets.UTF_8);
  }

  private static JSONObject parameterState(
      KataGoAnalysisWebSocketTransport transport, String param) throws Exception {
    String response = sendGtp(transport, "kata-get-param-state " + param);
    assertTrue(response.startsWith("= "), response);
    return new JSONObject(response.substring(2).trim());
  }

  /** KataGo's analysis engine ignores a top-level PDA, so it must travel in overrideSettings. */
  private static double playoutDoublingAdvantage(JSONObject query) {
    assertFalse(query.has("playoutDoublingAdvantage"), query.toString());
    return query.getJSONObject("overrideSettings").getDouble("playoutDoublingAdvantage");
  }

  private static void writeGtp(KataGoAnalysisWebSocketTransport transport, String command)
      throws IOException {
    OutputStream stdin = transport.stdin();
    stdin.write((command + "\n").getBytes(StandardCharsets.UTF_8));
    stdin.flush();
  }

  private static String readAvailable(InputStream input) throws IOException {
    int available = input.available();
    if (available == 0) {
      return "";
    }
    byte[] buffer = new byte[available];
    int read = input.read(buffer);
    return new String(buffer, 0, read, StandardCharsets.UTF_8);
  }

  private static void assertEof(InputStream input) {
    assertTimeoutPreemptively(
        Duration.ofSeconds(1), () -> assertEquals(-1, input.read()), "stream did not reach EOF");
  }

  private static int findHeaderEnd(byte[] bytes) {
    for (int i = 0; i < bytes.length - 3; i++) {
      if (bytes[i] == '\r'
          && bytes[i + 1] == '\n'
          && bytes[i + 2] == '\r'
          && bytes[i + 3] == '\n') {
        return i + 4;
      }
    }
    return -1;
  }

  private static JSONObject analysisResponse(
      String queryId, boolean duringSearch, String move, int visits) {
    return new JSONObject()
        .put("id", queryId)
        .put("isDuringSearch", duringSearch)
        .put("turnNumber", 0)
        .put(
            "moveInfos",
            new JSONArray()
                .put(new JSONObject().put("move", move).put("visits", visits).put("order", 0)));
  }

  private static JSONObject finalWithoutResults(String queryId) {
    return new JSONObject()
        .put("id", queryId)
        .put("isDuringSearch", false)
        .put("turnNumber", 0)
        .put("noResults", true);
  }

  public static final class TransportHarness implements AutoCloseable {
    private final FakeWebSocket webSocket;
    private final KataGoAnalysisWebSocketTransport transport;

    private TransportHarness(FakeWebSocket webSocket, KataGoAnalysisWebSocketTransport transport) {
      this.webSocket = webSocket;
      this.transport = transport;
    }

    public static TransportHarness open() throws Exception {
      FakeWebSocket webSocket = new FakeWebSocket();
      KataGoAnalysisWebSocketTransport transport =
          new KataGoAnalysisWebSocketTransport(
              "ws://127.0.0.1:12345", new FakeHttpClient(webSocket));
      transport.start();
      readAvailable(transport.stderr());
      return new TransportHarness(webSocket, transport);
    }

    public KataGoAnalysisWebSocketTransport transport() {
      return transport;
    }

    public JSONObject sentQuery(int index) {
      return webSocket.sentJson(index);
    }

    public void emit(JSONObject response) {
      webSocket.emit(response);
    }

    public void emitAnalysis(int index, boolean partial, int visits) {
      JSONObject response = analysisResponse(sentQuery(index).getString("id"), partial, "Q16", visits);
      response.getJSONArray("moveInfos").getJSONObject(0).put("winrate", 0.6)
          .put("pv", new JSONArray().put("Q16"));
      webSocket.emit(response);
    }

    public void closeFromServer(int statusCode, String reason) {
      webSocket.closeFromServer(statusCode, reason);
    }

    @Override
    public void close() {
      transport.close();
    }
  }

  private static final class FakeHttpClient extends HttpClient {
    private final HttpClient delegate = HttpClient.newHttpClient();
    private final FakeWebSocket webSocket;
    private final CompletableFuture<WebSocket> connection;

    private FakeHttpClient(FakeWebSocket webSocket) {
      this(webSocket, null);
    }

    private FakeHttpClient(FakeWebSocket webSocket, CompletableFuture<WebSocket> connection) {
      this.webSocket = webSocket;
      this.connection = connection;
    }

    @Override
    public WebSocket.Builder newWebSocketBuilder() {
      return new FakeWebSocketBuilder(webSocket, connection);
    }

    @Override
    public Optional<CookieHandler> cookieHandler() {
      return delegate.cookieHandler();
    }

    @Override
    public Optional<Duration> connectTimeout() {
      return delegate.connectTimeout();
    }

    @Override
    public Redirect followRedirects() {
      return delegate.followRedirects();
    }

    @Override
    public Optional<ProxySelector> proxy() {
      return delegate.proxy();
    }

    @Override
    public SSLContext sslContext() {
      return delegate.sslContext();
    }

    @Override
    public SSLParameters sslParameters() {
      return delegate.sslParameters();
    }

    @Override
    public Optional<Authenticator> authenticator() {
      return delegate.authenticator();
    }

    @Override
    public Version version() {
      return delegate.version();
    }

    @Override
    public Optional<Executor> executor() {
      return delegate.executor();
    }

    @Override
    public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
      throw new UnsupportedOperationException();
    }

    @Override
    public <T> CompletableFuture<HttpResponse<T>> sendAsync(
        HttpRequest request, HttpResponse.BodyHandler<T> handler) {
      throw new UnsupportedOperationException();
    }

    @Override
    public <T> CompletableFuture<HttpResponse<T>> sendAsync(
        HttpRequest request,
        HttpResponse.BodyHandler<T> handler,
        HttpResponse.PushPromiseHandler<T> pushPromiseHandler) {
      throw new UnsupportedOperationException();
    }
  }

  private static final class FakeWebSocketBuilder implements WebSocket.Builder {
    private final FakeWebSocket webSocket;
    private final CompletableFuture<WebSocket> connection;

    private FakeWebSocketBuilder(
        FakeWebSocket webSocket, CompletableFuture<WebSocket> connection) {
      this.webSocket = webSocket;
      this.connection = connection;
    }

    @Override
    public WebSocket.Builder header(String name, String value) {
      return this;
    }

    @Override
    public WebSocket.Builder connectTimeout(Duration timeout) {
      return this;
    }

    @Override
    public WebSocket.Builder subprotocols(String mostPreferred, String... lesserPreferred) {
      return this;
    }

    @Override
    public CompletableFuture<WebSocket> buildAsync(URI uri, WebSocket.Listener listener) {
      webSocket.listener = listener;
      if (connection != null) return connection;
      listener.onOpen(webSocket);
      return CompletableFuture.completedFuture(webSocket);
    }
  }

  private static final class ControlledConnection extends CompletableFuture<WebSocket> {
    private final boolean timeout;
    private final CountDownLatch waitEntered = new CountDownLatch(1);
    private Runnable beforeTimeout;

    private ControlledConnection(boolean timeout) {
      this.timeout = timeout;
    }

    @Override
    public <U> CompletableFuture<U> newIncompleteFuture() {
      // Drive the transport's handled-stage wait, while keeping the actual connection future
      // independently pending. No real twenty-second delay is needed to test abandonment.
      return new CompletableFuture<>() {
        @Override
        public U get(long duration, TimeUnit unit)
            throws InterruptedException, ExecutionException, TimeoutException {
          waitEntered.countDown();
          if (timeout) {
            if (beforeTimeout != null) beforeTimeout.run();
            throw new TimeoutException("controlled startup wait timeout");
          }
          return super.get(duration, unit);
        }
      };
    }
  }

  private static final class FakeWebSocket implements WebSocket {
    private final List<String> sentTexts = new ArrayList<>();
    private final ArrayDeque<CompletableFuture<WebSocket>> sendResults = new ArrayDeque<>();
    private WebSocket.Listener listener;
    private boolean outputClosed;
    private boolean inputClosed;
    private int closeCount;
    private int abortCount;
    private volatile boolean blockClose;
    private final CountDownLatch closeEntered = new CountDownLatch(1);
    private final CountDownLatch allowClose = new CountDownLatch(1);
    private volatile boolean blockAbort;
    private RuntimeException abortFailure;
    private final CountDownLatch abortEntered = new CountDownLatch(1);
    private final CountDownLatch allowAbort = new CountDownLatch(1);

    private JSONObject sentJson(int index) {
      return new JSONObject(sentTexts.get(index));
    }

    private CompletableFuture<WebSocket> deferNextSend() {
      CompletableFuture<WebSocket> result = new CompletableFuture<>();
      sendResults.add(result);
      return result;
    }

    private void failNextSend(Throwable failure) {
      CompletableFuture<WebSocket> result = new CompletableFuture<>();
      result.completeExceptionally(failure);
      sendResults.add(result);
    }

    private void emit(JSONObject response) {
      assertNotNull(listener);
      listener.onText(this, response.toString(), true);
    }

    private void emitRaw(String response) {
      assertNotNull(listener);
      listener.onText(this, response, true);
    }

    private void closeFromServer(int statusCode, String reason) {
      inputClosed = true;
      outputClosed = true;
      listener.onClose(this, statusCode, reason);
    }

    private void errorFromServer(Throwable failure) {
      listener.onError(this, failure);
    }

    @Override
    public CompletableFuture<WebSocket> sendText(CharSequence data, boolean last) {
      sentTexts.add(data.toString());
      return sendResults.isEmpty() ? CompletableFuture.completedFuture(this) : sendResults.remove();
    }

    @Override
    public CompletableFuture<WebSocket> sendBinary(ByteBuffer data, boolean last) {
      return CompletableFuture.completedFuture(this);
    }

    @Override
    public CompletableFuture<WebSocket> sendPing(ByteBuffer message) {
      return CompletableFuture.completedFuture(this);
    }

    @Override
    public CompletableFuture<WebSocket> sendPong(ByteBuffer message) {
      return CompletableFuture.completedFuture(this);
    }

    @Override
    public CompletableFuture<WebSocket> sendClose(int statusCode, String reason) {
      closeCount++;
      closeEntered.countDown();
      if (blockClose) {
        try {
          if (!allowClose.await(5, TimeUnit.SECONDS)) {
            throw new AssertionError("timed out waiting to release WebSocket close");
          }
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw new AssertionError(interrupted);
        }
      }
      outputClosed = true;
      return CompletableFuture.completedFuture(this);
    }

    @Override
    public void request(long n) {}

    @Override
    public String getSubprotocol() {
      return "";
    }

    @Override
    public boolean isOutputClosed() {
      return outputClosed;
    }

    @Override
    public boolean isInputClosed() {
      return inputClosed;
    }

    @Override
    public void abort() {
      abortCount++;
      abortEntered.countDown();
      if (blockAbort) {
        try {
          if (!allowAbort.await(5, TimeUnit.SECONDS)) {
            throw new AssertionError("timed out waiting to release WebSocket abort");
          }
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw new AssertionError(interrupted);
        }
      }
      if (abortFailure != null) throw abortFailure;
      outputClosed = true;
      inputClosed = true;
    }
  }
}
