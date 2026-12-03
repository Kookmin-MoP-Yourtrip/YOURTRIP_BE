package backend.yourtrip.global.ai.openai;

import static org.assertj.core.api.Assertions.assertThat;

import backend.yourtrip.global.ai.AiCourseMetrics;
import backend.yourtrip.global.ai.LlmCall;
import backend.yourtrip.global.ai.LlmResponseParser;
import backend.yourtrip.global.ai.LlmRetryExecutor;
import backend.yourtrip.global.ai.config.AiLlmProperties;
import backend.yourtrip.global.ai.config.AiLlmProperties.Agent;
import backend.yourtrip.global.ai.config.AiLlmProperties.OpenAi;
import backend.yourtrip.global.ai.config.AiLlmProperties.Retry;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * LLM 호출이 <b>스레드를 쥐지 않는다</b>는 것을 직접 보인다.
 *
 * <p>"논블로킹으로 바꿨다"는 코드를 읽어서는 증명되지 않는다 — 어딘가에서 {@code block()}이 남아 있어도
 * 테스트는 통과한다. 그래서 두 가지를 <b>관측</b>한다.
 * <ol>
 *   <li><b>스레드 수</b> — 호출이 서버 응답을 기다리는 동안(= 호출이 가장 오래 머무는 상태) JVM 스레드 수가
 *       늘지 않는다. 호출당 스레드 하나였다면 호출 수만큼 늘었을 것이다.</li>
 *   <li><b>소켓</b> — 호출을 취소하면 서버 쪽 소켓이 실제로 닫힌다. "취소됐다"는 future 상태가 아니라 선로 위의
 *       사건으로 확인한다.</li>
 * </ol>
 *
 * <p>서버는 WireMock이 아니라 <b>날 소켓</b>이다. WireMock(Jetty)은 지연 응답 하나당 서버 스레드를 하나 쥐어,
 * 같은 JVM 안에서 스레드 수 측정을 오염시킨다. 날 소켓 서버는 연결을 받아 두기만 하고 스레드를 쓰지 않으며,
 * 응답은 우리가 원할 때 내보낸다.
 */
@DisplayName("LLM 호출은 기다리는 동안 스레드를 쥐지 않는다")
class LlmCallNonBlockingTest {

    private static final String AGENT = "curator";
    private static final String SERVER_THREAD_PREFIX = "raw-server-";
    private static final String BODY = """
        {"id":"x","object":"chat.completion","created":0,"model":"gpt-test",
         "choices":[{"index":0,"message":{"role":"assistant","content":"{\\"title\\":\\"t\\"}"},
         "finish_reason":"stop"}]}""";

    record Plan(String title) {}

    private RawServer server;

    @BeforeEach
    void startServer() throws IOException {
        server = new RawServer();
    }

    @AfterEach
    void stopServer() {
        server.close();
    }

    @Test
    @DisplayName("응답을 기다리는 호출 20건과 슬롯을 기다리는 호출 15건이 있어도 스레드 수가 늘지 않는다")
    void waitingCallsHoldNoThreads() throws Exception {
        // 슬롯 5 — 20건 중 5건은 서버 응답을, 15건은 슬롯을 기다린다. 두 종류의 대기를 한 번에 본다.
        OpenAiLlmClient client = client(5);

        // 웜업: 이벤트 루프·타이머 스레드는 처음 쓸 때 만들어져 그대로 남는다. 한 번 같은 규모로 돌려
        // 그 스레드들이 생긴 뒤를 기준선으로 삼는다 — 재려는 것은 "호출 수에 비례해 느는가"다.
        runRound(client, 20);
        long baseline = appThreadCount();

        List<CompletableFuture<Plan>> inFlight = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            inFlight.add(client.generateAsync(call()));
        }
        server.awaitConnections(5);
        Thread.sleep(500);
        long during = appThreadCount();

        System.out.printf("[스레드] 기준선 %d, 호출 20건 대기 중 %d%n", baseline, during);
        assertThat(inFlight).as("모두 아직 끝나지 않았다").allMatch(future -> !future.isDone());
        assertThat(during - baseline)
            .as("호출 20건이 기다리는 동안 늘어난 스레드 수 — 호출당 스레드 하나였다면 20 이다")
            .isLessThanOrEqualTo(3);

        // 뒷정리: 응답을 내보내 모두 끝낸다. 슬롯 순서대로 5건씩 풀려 20건이 모두 성공해야 한다.
        server.respondToAll();
        for (CompletableFuture<Plan> future : inFlight) {
            assertThat(future.get(10, TimeUnit.SECONDS).title()).isEqualTo("t");
        }
    }

    @Test
    @DisplayName("호출을 취소하면 서버 쪽 소켓이 실제로 닫힌다")
    void cancellingClosesTheSocket() throws Exception {
        OpenAiLlmClient client = client(5);

        CompletableFuture<Plan> future = client.generateAsync(call());
        Socket accepted = server.awaitConnections(1).get(0);
        accepted.setSoTimeout(2_000);
        // 요청 바이트를 비워 둔 채 EOF 를 기다릴 수는 없다 — 먼저 요청을 끝까지 읽어, 이후의 EOF 가 "클라이언트가 닫았다"를
        // 뜻하게 한다(서버는 아직 응답하지 않았다).
        readRequest(accepted);
        Thread.sleep(300);

        long cancelledAt = System.nanoTime();
        assertThat(future.cancel(true)).isTrue();

        int read;
        try {
            read = accepted.getInputStream().read();
        } catch (SocketTimeoutException e) {
            read = Integer.MIN_VALUE;
        }
        long closedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelledAt);

        assertThat(read).as("서버가 읽으면 연결 종료(EOF)여야 한다 — 시간 초과면 소켓이 안 닫힌 것이다").isEqualTo(-1);
        assertThat(closedMs).as("취소 뒤 소켓이 닫히기까지").isLessThan(1_000);
    }

    // ── 배선·도우미 ───────────────────────────────────────────────────────────

    private OpenAiLlmClient client(int maxConcurrentCalls) {
        String baseUrl = "http://localhost:" + server.port();
        AiLlmProperties properties = new AiLlmProperties("openai", 20_000, maxConcurrentCalls,
            new Retry(1, 1, 0.01, 0.02, 0.0),
            Map.of(AGENT, new Agent("gpt-test", null, 256, null)),
            new OpenAi("test-api-key", baseUrl));
        return new OpenAiLlmClient(properties, new LlmResponseParser(new ObjectMapper()),
            new LlmRetryExecutor(properties), new AiCourseMetrics(new SimpleMeterRegistry()),
            OpenAiChatTransport.create(baseUrl, "test-api-key", 20_000));
    }

    private static LlmCall<Plan> call() {
        return new LlmCall<>(AGENT, "system", "user", Plan.class, null);
    }

    /** 호출 {@code count}건을 던지고 서버가 곧바로 답해 모두 끝낸다. 웜업 용도다. */
    private void runRound(OpenAiLlmClient client, int count) throws Exception {
        server.autoRespond(true);
        List<CompletableFuture<Plan>> futures = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            futures.add(client.generateAsync(call()));
        }
        for (CompletableFuture<Plan> future : futures) {
            future.get(15, TimeUnit.SECONDS);
        }
        server.autoRespond(false);
        // 서버 쪽 정리 스레드와 커넥션이 가라앉을 시간을 준다.
        Thread.sleep(500);
    }

    /** 테스트 서버 스레드를 뺀, JVM 안의 살아 있는 스레드 수. */
    private static long appThreadCount() {
        return Thread.getAllStackTraces().keySet().stream()
            .filter(Thread::isAlive)
            .filter(thread -> !thread.getName().startsWith(SERVER_THREAD_PREFIX))
            .count();
    }

    /** HTTP 요청 하나(헤더 + Content-Length 만큼의 본문)를 끝까지 읽는다. */
    private static void readRequest(Socket socket) throws IOException {
        InputStream in = socket.getInputStream();
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        byte[] terminator = {'\r', '\n', '\r', '\n'};
        int matched = 0;
        while (matched < terminator.length) {
            int b = in.read();
            if (b < 0) {
                return;
            }
            head.write(b);
            matched = b == terminator[matched] ? matched + 1 : (b == terminator[0] ? 1 : 0);
        }
        int contentLength = 0;
        for (String line : head.toString(StandardCharsets.ISO_8859_1).split("\r\n")) {
            if (line.toLowerCase().startsWith("content-length:")) {
                contentLength = Integer.parseInt(line.substring("content-length:".length()).trim());
            }
        }
        in.readNBytes(contentLength);
    }

    /**
     * 연결을 받아 두기만 하는 서버. 받은 소켓마다 스레드를 쓰지 않는다 — 수락 스레드 하나가 목록에 담아 둘 뿐이고,
     * 응답은 {@link #respondToAll} 이나 자동 응답 모드에서만 별도 스레드가 내보낸다.
     */
    private static final class RawServer implements AutoCloseable {

        private final ServerSocket serverSocket;
        private final List<Socket> accepted = new CopyOnWriteArrayList<>();
        private final ExecutorService responders = Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, SERVER_THREAD_PREFIX + "responder");
            thread.setDaemon(true);
            return thread;
        });
        private final Thread acceptor;
        private volatile boolean autoRespond;
        private volatile boolean closed;

        RawServer() throws IOException {
            serverSocket = new ServerSocket(0, 200, InetAddress.getLoopbackAddress());
            acceptor = new Thread(this::acceptLoop, SERVER_THREAD_PREFIX + "acceptor");
            acceptor.setDaemon(true);
            acceptor.start();
        }

        int port() {
            return serverSocket.getLocalPort();
        }

        void autoRespond(boolean enabled) {
            autoRespond = enabled;
        }

        private void acceptLoop() {
            while (!closed) {
                try {
                    Socket socket = serverSocket.accept();
                    if (autoRespond) {
                        responders.execute(() -> respond(socket));
                    } else {
                        accepted.add(socket);
                    }
                } catch (IOException e) {
                    return;
                }
            }
        }

        /** 연결이 {@code count}개 이상 들어올 때까지 기다리고, 받아 둔 소켓 목록을 돌려준다. */
        List<Socket> awaitConnections(int count) throws InterruptedException {
            long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (accepted.size() < count) {
                if (System.nanoTime() > limit) {
                    throw new AssertionError("연결이 10초 안에 " + count + "개 들어오지 않았다 (현재 "
                        + accepted.size() + ")");
                }
                Thread.sleep(10);
            }
            return List.copyOf(accepted);
        }

        /** 받아 둔 연결과 앞으로 들어올 연결(슬롯이 비어 늦게 나가는 호출)에 모두 응답한다. */
        void respondToAll() {
            autoRespond = true;
            for (Socket socket : accepted) {
                responders.execute(() -> respond(socket));
            }
            accepted.clear();
        }

        private void respond(Socket socket) {
            try (socket) {
                readRequest(socket);
                byte[] body = BODY.getBytes(StandardCharsets.UTF_8);
                String head = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: "
                    + body.length + "\r\nConnection: close\r\n\r\n";
                socket.getOutputStream().write(head.getBytes(StandardCharsets.ISO_8859_1));
                socket.getOutputStream().write(body);
                socket.getOutputStream().flush();
            } catch (IOException ignored) {
                // 클라이언트가 먼저 닫은 연결이다.
            }
        }

        @Override
        public void close() {
            closed = true;
            try {
                serverSocket.close();
            } catch (IOException ignored) {
                // 정리 중 오류는 무시한다.
            }
            for (Socket socket : accepted) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                    // 정리 중 오류는 무시한다.
                }
            }
            responders.shutdownNow();
        }
    }
}
