# LLM 호출을 스레드 없이 기다리게 바꾸기

> 장소 API(네이버·카카오·TourAPI)는 #230에서 논블로킹으로 바꿨다. 이 작업은 **LLM 호출**을 같은 방식으로 바꾼다.
> 전송 계층 교체(Spring AI → WebClient 직접 호출)는 #231에서 먼저 끝냈고, 여기서는 그 위에서 호출을 비동기로 만든다.

## 1. 왜 바꾸는가

AI 코스 생성 요청은 Tomcat 스레드를 반납하고 `aiRequestExecutor`에서 돈다(#228). 그런데 그 요청이 부르는 LLM 호출은 **호출 하나당 스레드 하나**(`aiAgentExecutor`, 슬롯 × 4 = 20스레드)가 붙어 돌았다.
그 스레드는 호출이 시작되자마자 일을 하지 않고 다음 세 곳에서 잤다.

| 기다리는 곳 | 종전 | 지금 |
|---|---|---|
| 슬롯(`llm.max-concurrent-calls`) 대기 | `Semaphore.tryAcquire` — 스레드가 잔다 | `AsyncPermitGate` 대기열의 항목 |
| HTTP 응답 대기(3~10초) | `block()` — 스레드가 잔다 | Netty 이벤트 루프가 소켓 이벤트로 깨운다 |
| 재시도 백오프 | `Thread.sleep` | `Mono.delay` 타이머 |

"요청 스레드는 반납했는데 외부 호출 스레드는 뭘 하나?"에 대한 답이 "자고 있다"였다. 이제는 "기다리는 동안 어떤 스레드도 쥐지 않는다"다.

## 2. 결정과 근거

### 호출 방식: WebClient 직접 호출 (Spring AI 스트리밍 아님)
Spring AI가 논블로킹으로 내주는 것은 스트리밍(`Flux`)뿐이다. 응답을 한 번에 받는 우리 호출에는 청크 조립·idle 타임아웃만 늘고 얻는 것이 없다. #231에서 전송을 WebClient로 바꿔 두었으므로 `exchange()`가 이미 `Mono`다.

### 동시 호출 상한은 커넥션 풀이 아니라 슬롯 게이트가 정한다
`llm.max-concurrent-calls`(5)는 보호 장치가 아니라 **조직 TPM 한도를 나눠 쓰는 예산**이다(STEP-4-4 실측). 커넥션 풀 크기(`maxConnections`)로 대신하면 자원 한도가 정책을 몰래 대신하고, 풀이 가득 찼을 때의 대기(`pendingAcquire`)는 지표·타임아웃·폴백을 따로 달아야 한다. 풀은 슬롯보다 넉넉한 50으로 두어 평소 닿지 않는 자원 한도로만 남긴다.

### 슬롯은 호출 전체(재시도·백오프 포함)에 걸쳐 쥔다
백오프 중에 슬롯을 풀어 주면, 같은 TPM 한도를 기다리던 다른 호출이 그 틈에 들어와 429를 키운다. 슬롯은 "이 호출이 한도를 쓰고 있다"는 표시이므로 호출이 끝날 때까지 쥔다.

### 슬롯 대기에 별도 상한을 두지 않는다
종전 대기 상한(스레드 20 + 큐 50 = 약 70건)은 **스레드풀 크기의 부산물**이었다. 대기는 이미 세 곳에서 묶인다.
- 각 대기: `llm.timeout-ms`(20초)에서 끊긴다
- 요청 전체: `ai.course.budget-ms`(35초)가 막는다
- 대기자 수: 요청 풀(32) × 요청당 호출 수(최대 `MAX_TRIP_DAYS` = 5일)가 이미 묶는다

상한을 따로 두면 풀 크기의 부산물이던 값을 설정으로 굳히게 된다.

### 게이트는 직접 만든다 (`AsyncPermitGate`)
`Semaphore`는 대기가 스레드를 재우고, Reactor Netty의 `reactor-pool`은 의존성에 노출돼 있지 않다(셰이딩). 락 하나로 보호하는 FIFO 게이트를 만들었다.
- **FIFO 직접 인계** — 반납은 대기자에게 허가를 직접 넘겨, 새로 온 호출이 줄 선 호출을 앞지르지 못한다
- **취소가 허가를 새게 하지 않는다** — 대기 중 취소는 대기열에서 빠지고, 허가를 받은 직후의 취소는 그 허가를 반납한다
- **대기 제한을 게이트가 직접 건다** — `acquire(Duration)`. 스트레스 테스트가 실제 경합을 잡았다: `acquire().timeout()`처럼 중간에 연산자를 끼우면 타임아웃과 겹쳐 도착한 허가를 그 연산자가 버리는데, 허가를 준 쪽은 이를 알 수 없어 **허가가 샌다**. 4,000개 호출로 무작위 취소·타임아웃을 섞는 테스트가 3번에 1번꼴로 실패했고, 타이머를 게이트 안으로 옮긴 뒤 12/12 통과했다

### 재시도는 Reactor 사슬 안에서 한다
- 전송 재시도: `retryWhen(Retry.from(..))` + 순수 함수 `backoffMillis` + `Mono.delay(.., Scheduler)`. 판정 로직(`isRetriable`)과 백오프 계산은 그대로다
- 의미 재시도(200인데 깨진 응답): 같은 사슬 안에서 `onErrorResume`으로 다시 호출
- `Sleeper` 이음매는 타이머 `Scheduler` 주입으로 대체했다. 테스트는 지연을 기록만 하고 즉시 실행하는 `InstantDelayScheduler`를 쓴다(`reactor-test` 의존성 없이)

### 응답 파싱은 이벤트 루프에서 한다
작은 JSON 한 건이라 스레드를 옮길 값이 없다. 스레드 홉을 넣으면 풀을 하나 다시 도입하는 셈이 된다.

## 3. 취소는 어떻게 달라졌는가

| | 종전 | 지금 |
|---|---|---|
| 취소 수단 | 호출 스레드를 `interrupt` → `block()`이 깨어 예외 | 구독을 `cancel()` → 신호가 사슬을 거슬러 올라감 |
| 슬롯 대기 중 | 세마포어 대기가 인터럽트로 깨어 빠짐 | 게이트 대기열에서 항목이 빠짐 |
| HTTP 응답 대기 중 | `block()`이 취소하며 요청이 닫힘 | 소켓이 닫힘 |
| 백오프 중 | `sleep`이 인터럽트로 깨어남 | `Mono.delay` 타이머가 해제됨 — **다음 요청이 나가지 않음** |
| 결말 지표 | 스레드의 인터럽트 표시를 보고 추정 | 사슬의 취소 신호에서 직접 기록 |

`generateAsync`가 돌려주는 future는 `Mono.toFuture()` 그대로라 `cancel`이 곧 구독 취소다. **파생 future(`thenApply`·`handle`)를 취소하면 호출은 계속 돈다** — `CuratorAgent`가 원본 future 목록을 따로 쥐고 그쪽을 취소하는 이유이며, 학습 테스트(`LlmCallCancellationLearningTest` Q1-1)로 고정했다.

동기 `generate`는 같은 사슬을 `block()`한다(벤치마크·테스트용). 기다리는 스레드가 인터럽트되면 `block()`이 구독을 취소해 호출이 거기서 멈추고, `InterruptedException`을 원인으로 한 예외를 `LlmTransportException`으로 번역해 올린다.

## 4. 제거한 것

- `aiAgentExecutor` 빈, `agentExecutorFor`, `THREADS_PER_PERMIT`, 메트릭 바인더의 해당 항목
- `AgentExecutorSizingLearningTest`와 풀 크기·거부 정책 단언
- `LlmClient.generateAsync(call, executor)`의 executor 인자, `InterruptibleFuture`(`FutureTask` 다리)
- `Semaphore`, 스레드 인터럽트 표시로 취소를 추정하던 판정

`aiRequestExecutor`(32스레드, 큐 0, `AbortPolicy` → 429 `AI_COURSE_BUSY`)는 **그대로 둔다**. 요청 하나가 `Future.get`·`allOf`로 기다리는 동안 요청 스레드 하나를 쥐는 것은 이 작업의 범위 밖이다.

> `docs/tasks/llm-performance/`·`ai-admission-day-weight/`·`ai-course-day-limit/`의 `aiAgentExecutor` 서술은 **그 시점의 측정 기록**이다. 고치지 않는다. 이후 제거됐다.

## 5. 지표와 집계 스크립트

- `ai.llm.permit.wait`의 `result=interrupted`를 **`cancelled`**로 바꿨다. 스레드를 인터럽트하던 시절의 이름이고, 지금은 호출자의 취소다. 값은 `acquired`·`timeout`·`cancelled` 세 가지이고 0 시계열 등록은 그대로다
- 게이지 `ai.llm.permits.in_use`·`waiting`은 이름과 의미가 같고 `AsyncPermitGate`에서 읽는다. `waiting`은 이제 **스레드가 아니라 대기열에 선 호출 수**다
- `aggregate-ai.py`·`aggregate-arrival.py`는 `result == 'timeout'`만 읽어 영향이 없다
- `aggregate-bulkhead.py`는 `aiAgentExecutor` 지표가 없는 JAR에서 "내부 잔여 소진"을 **조용히 0초로** 내놓을 수 있었다(없는 시계열을 0으로 읽으면 첫 샘플에서 "소진"이 된다). 풀이 있었는지를 지표 존재로 판별해, 없으면 `ai_llm_permits_in_use + waiting`(같은 뜻의 "남은 LLM 작업")으로 갈아 읽고 출력에 "aiAgentExecutor 없음"을 명시한다. #230의 세대 판별과 같은 방식이다

## 6. 검증

- `AsyncPermitGateTest` — 8건. FIFO 인계, 취소·타임아웃에서 허가가 새지 않음, 중복 반납 멱등, 4,000개 무작위 스트레스(동시 보유 상한 초과 없음)
- `LlmRetryExecutorTest` — 백오프 간격 순서, 재시도마다 소스 재구독, 비재시도 예외 통과, 소진 시 `LlmTransportException`
- `OpenAiWireFormatTest` — 요청 본문·헤더가 전환 전과 같은 바이트임(전송 계층 교체 때 만든 골든 테스트가 그대로 통과)
- `LlmCallCancellationLearningTest` — 취소가 즉시 슬롯을 돌려주고 `cancelled`로 기록됨, 파생 future 함정, 백오프 중 취소 시 두 번째 요청이 나가지 않음
- 전체 테스트 통과

## 7. 이 작업에서 다루지 않은 것

- **요청 스레드가 기다림을 쥐는 문제** — `PlannerAgent`는 `future.get`, `CuratorAgent`는 `allOf(...).get`으로 기다리며 `ai-request-N` 스레드 하나를 쥔다. 파이프라인 전체를 비동기로 잇는 것은 별도 작업이다
- **슬롯 대기의 에이전트별 상한과 혼잡 신호** — Planner가 슬롯을 오래 기다릴 때 Curator를 먼저 포기하는 식의 정책
- **429 `Retry-After` 헤더 해석** — 지금은 헤더를 보지 않고 고정 백오프를 쓴다
- **실제 응답의 토큰 사용량 모양 확인** — `reasoning_tokens`·`cached_tokens` DTO는 실응답으로 검증하지 않았다
- **네티 타임아웃의 재시도 분류에 대한 단위 테스트** — `WebClientRequestException`·`ReadTimeoutException`이 재시도 대상이라는 판정은 직접 검증이 없다

## 8. 다음 단계

부하테스트로 3세대를 같은 시나리오·시드로 비교한다: 기준선(`4cff651`) → 장소 API 전환(#230) → LLM 전환(이 작업). 비용과 네이버 한도를 쓰므로 시나리오와 규모는 별도로 정한다.
