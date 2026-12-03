package backend.yourtrip.global.ai;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.core.publisher.MonoSink;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

/**
 * <b>스레드를 쥐지 않고 기다리는</b> 동시 실행 허가 게이트 — {@code java.util.concurrent.Semaphore}의 논블로킹판.
 *
 * <p>{@code llm.max-concurrent-calls}가 이 게이트다. 그 값은 보호 장치가 아니라 조직 TPM 한도를 나눠 쓰는
 * rate limit 예산이라(STEP-4-4 실측으로 정했다) 커넥션 풀 크기로 대신할 수 없다. 종전에는
 * {@code Semaphore.tryAcquire}가 호출 스레드를 재우며 기다렸는데, 호출이 논블로킹이 되면 그 대기도 스레드
 * 없이 일어나야 한다. 허가를 기다리는 호출은 이 클래스의 대기열에 <b>항목으로</b> 서 있을 뿐이다.
 *
 * <h2>계약</h2>
 * <ul>
 *   <li><b>FIFO</b> — 먼저 온 호출이 먼저 허가를 받는다. 반납은 대기자에게 허가를 <b>직접 넘겨주므로</b>
 *       (풀에 돌려놓고 가져가게 하지 않는다) 새로 온 호출이 줄 선 호출을 앞지르지 못한다.</li>
 *   <li><b>구독해야 줄에 선다</b> — {@link #acquire()}는 조립만으로는 아무것도 하지 않는다.</li>
 *   <li><b>취소가 허가를 새게 하지 않는다</b> — 대기 중 취소는 대기열에서 빠지고, 허가를 받은 직후의 취소는
 *       그 허가를 반납한다. 허가를 쥔 채로 호출이 끝나면 {@link Permit#release()}가 반납한다(여러 번 불러도 한 번만).</li>
 *   <li><b>대기 시간 제한은 게이트가 직접 건다</b> — {@link #acquire(Duration)}. {@code acquire().timeout(..)}처럼
 *       중간에 연산자를 끼우면 안 된다. 타임아웃이 난 바로 그 순간 도착한 허가를 그 연산자가 버리는데, 허가를
 *       준 쪽(게이트)은 이를 알 방법이 없어 <b>허가가 새기 때문이다</b>(스트레스 테스트가 잡은 실제 경합).
 *       {@link #acquire(Duration)}의 결과는 {@code Mono.usingWhen}에 바로 연결한다.</li>
 *   <li><b>대기 상한을 두지 않는다</b> — 대기자 수는 호출하는 쪽(요청 풀 크기와 요청당 호출 수)이 이미 묶고,
 *       각 대기는 {@code timeout}과 요청 예산에서 끊긴다. 상한을 따로 두면 스레드풀 크기의 부산물이던
 *       종전 70건 같은 값을 설정으로 굳히게 된다.</li>
 * </ul>
 *
 * <p>상태는 락 하나로 보호한다. 허가가 몇 개 안 되고 호출이 초당 수십 건 수준이라 경합이 문제가 되지 않고,
 * 락 없는 구현보다 정확성을 검증하기 쉽다. <b>하류로 신호를 내보내는 일({@code sink.success})은 락 밖에서</b>
 * 한다 — 락을 쥔 채 하류 코드가 돌면 재진입과 지연이 생긴다.
 */
public final class AsyncPermitGate {

    private final int maxPermits;
    private final Scheduler timer;
    private final ReentrantLock lock = new ReentrantLock();
    private final ArrayDeque<Waiter> queue = new ArrayDeque<>();
    /** 지금 비어 있는 허가 수. {@code 0}보다 크면 대기열은 비어 있다(반납이 대기자에게 직접 넘기므로). */
    private int available;

    public AsyncPermitGate(int maxPermits) {
        this(maxPermits, Schedulers.parallel());
    }

    /** 대기 제한 타이머를 갈아끼울 수 있는 생성자. 테스트가 가상 시간을 쓰려는 이음매다. */
    public AsyncPermitGate(int maxPermits, Scheduler timer) {
        if (maxPermits <= 0) {
            throw new IllegalArgumentException("허가 수는 양수여야 한다: " + maxPermits);
        }
        this.maxPermits = maxPermits;
        this.available = maxPermits;
        this.timer = timer;
    }

    /**
     * 허가 하나를 기다린다. 구독 시점에 줄에 서고, 허가를 받으면 {@link Permit}을 내보낸다.
     *
     * <p>받은 {@link Permit}은 <b>반드시 반납해야 한다</b> — {@code Mono.usingWhen(gate.acquire(), ..., Permit::release)}로
     * 쓰면 완료·오류·취소 어느 경로에서도 반납된다.
     */
    public Mono<Permit> acquire() {
        return acquire(null);
    }

    /**
     * {@link #acquire()}에 대기 시간 제한을 건다. 제한을 넘기면 줄에서 빠지고 {@link TimeoutException}으로 끝난다.
     *
     * @param timeout {@code null}이면 제한 없이 기다린다
     */
    public Mono<Permit> acquire(Duration timeout) {
        return Mono.create(sink -> {
            Waiter waiter = new Waiter(sink);
            // 취소 훅을 먼저 단다. 구독 직후에 이미 취소됐다면 훅이 곧바로 실행되고, 아래 락 안에서
            // 그 상태를 보고 허가를 가져가지 않는다.
            sink.onCancel(() -> cancel(waiter));

            Permit granted = null;
            lock.lock();
            try {
                if (waiter.state == WaiterState.CANCELLED) {
                    return;
                }
                if (available > 0) {
                    available--;
                    waiter.state = WaiterState.GRANTED;
                    granted = waiter.permit = new Permit(this);
                } else {
                    queue.addLast(waiter);
                }
            } finally {
                lock.unlock();
            }
            if (granted != null) {
                sink.success(granted);
            } else if (timeout != null) {
                waiter.timer = timer.schedule(() -> expire(waiter), timeout.toNanos(), TimeUnit.NANOSECONDS);
            }
        });
    }

    /** 대기 제한이 지났다. 아직 줄에 서 있을 때만 빠지고 실패로 끝난다 — 이미 허가를 받았다면 아무것도 하지 않는다. */
    private void expire(Waiter waiter) {
        boolean expired = false;
        lock.lock();
        try {
            if (waiter.state == WaiterState.WAITING) {
                waiter.state = WaiterState.CANCELLED;
                queue.remove(waiter);
                expired = true;
            }
        } finally {
            lock.unlock();
        }
        if (expired) {
            waiter.sink.error(new TimeoutException("허가를 기다린 시간이 제한을 넘었다"));
        }
    }

    /** 지금 쥐고 있는 허가 수. */
    public int inUse() {
        lock.lock();
        try {
            return maxPermits - available;
        } finally {
            lock.unlock();
        }
    }

    /** 허가를 기다리는 호출 수. */
    public int waiting() {
        lock.lock();
        try {
            return queue.size();
        } finally {
            lock.unlock();
        }
    }

    public int maxPermits() {
        return maxPermits;
    }

    /** 대기자의 취소. 줄에 서 있으면 빠지고, 이미 허가를 받았다면 그 허가를 반납한다. */
    private void cancel(Waiter waiter) {
        Permit toRelease = null;
        lock.lock();
        try {
            if (waiter.state == WaiterState.WAITING) {
                waiter.state = WaiterState.CANCELLED;
                queue.remove(waiter);
                waiter.disposeTimer();
                return;
            }
            if (waiter.state == WaiterState.GRANTED) {
                // 허가는 이미 나갔는데 받을 쪽이 취소됐다. 신호가 전달되든 버려지든 이 허가는 쓰이지 않는다.
                toRelease = waiter.permit;
            }
        } finally {
            lock.unlock();
        }
        if (toRelease != null) {
            toRelease.release();
        }
    }

    /** 허가 하나를 돌려받아 대기자에게 넘기거나, 대기자가 없으면 비어 있는 허가로 되돌린다. */
    private void giveBack() {
        Waiter next;
        Permit handedOff = null;
        lock.lock();
        try {
            // 취소된 대기자는 취소 시점에 대기열에서 빠지므로, 여기서 꺼내는 대기자는 모두 WAITING 이다.
            next = queue.pollFirst();
            if (next == null) {
                available++;
            } else {
                next.state = WaiterState.GRANTED;
                handedOff = next.permit = new Permit(this);
            }
        } finally {
            lock.unlock();
        }
        if (next != null) {
            next.disposeTimer();
            next.sink.success(handedOff);
        }
    }

    /**
     * 허가 하나. {@link #release()}는 <b>여러 번 불러도 한 번만</b> 반납한다 — 완료 경로와 취소 경로가 겹쳐
     * 두 번 불려도 허가 수가 부풀지 않게 하려는 것이다.
     */
    public static final class Permit {

        private final AsyncPermitGate gate;
        private final AtomicBoolean released = new AtomicBoolean();

        private Permit(AsyncPermitGate gate) {
            this.gate = gate;
        }

        public void release() {
            if (released.compareAndSet(false, true)) {
                gate.giveBack();
            }
        }
    }

    private enum WaiterState { WAITING, GRANTED, CANCELLED }

    /** 줄에 선 호출 하나. 상태는 게이트의 락 안에서만 바뀐다. */
    private static final class Waiter {

        private final MonoSink<Permit> sink;
        private WaiterState state = WaiterState.WAITING;
        private Permit permit;
        private volatile Disposable timer;

        private Waiter(MonoSink<Permit> sink) {
            this.sink = sink;
        }

        private void disposeTimer() {
            Disposable scheduled = timer;
            if (scheduled != null) {
                scheduled.dispose();
            }
        }
    }
}
