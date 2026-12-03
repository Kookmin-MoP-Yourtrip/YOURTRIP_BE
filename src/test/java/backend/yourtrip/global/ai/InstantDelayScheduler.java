package backend.yourtrip.global.ai;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.scheduler.Scheduler;

/**
 * 지연 실행을 <b>기록만 하고 즉시</b> 실행하는 테스트용 스케줄러.
 *
 * <p>{@code Mono.delay(.., scheduler)}가 이 스케줄러에 올라오면 요청된 지연 시간을 남기고 바로 신호를 낸다.
 * 백오프가 4초까지 늘어나는 시나리오도 밀리초 안에 끝나고, 어떤 간격으로 기다리려 했는지는 그대로 확인할 수 있다.
 * (가상 시간용 {@code reactor-test}를 들이지 않으려는 최소 구현이다.)
 */
public final class InstantDelayScheduler implements Scheduler {

    private final List<Long> delaysMillis = new ArrayList<>();

    /** 지금까지 요청된 지연(밀리초), 요청 순서대로. */
    public synchronized List<Long> delaysMillis() {
        return List.copyOf(delaysMillis);
    }

    @Override
    public Disposable schedule(Runnable task) {
        task.run();
        return Disposables.disposed();
    }

    @Override
    public Disposable schedule(Runnable task, long delay, TimeUnit unit) {
        synchronized (this) {
            delaysMillis.add(unit.toMillis(delay));
        }
        task.run();
        return Disposables.disposed();
    }

    @Override
    public Worker createWorker() {
        throw new UnsupportedOperationException("테스트용 스케줄러는 워커를 만들지 않는다");
    }
}
