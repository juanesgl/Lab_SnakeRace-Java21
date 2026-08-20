package co.eci.snake.concurrency;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

public final class PauseControl {
  private final ReentrantLock lock = new ReentrantLock();
  private final Condition resumed = lock.newCondition();
  private boolean paused;
  private int activeParties;
  private CountDownLatch suspension;

  public PauseControl(int initialParties) {
    this.activeParties = Math.max(0, initialParties);
  }

  public void pause() {
    lock.lock();
    try {
      if (!paused) {
        paused = true;
        suspension = new CountDownLatch(activeParties);
      }
    } finally {
      lock.unlock();
    }
  }

  public void resume() {
    lock.lock();
    try {
      paused = false;
      suspension = null;
      resumed.signalAll();
    } finally {
      lock.unlock();
    }
  }

  public void awaitIfPaused() throws InterruptedException {
    lock.lock();
    try {
      if (paused) {
        CountDownLatch current = suspension;
        if (current != null) current.countDown();
        while (paused) {
          resumed.await();
        }
      }
    } finally {
      lock.unlock();
    }
  }

  public void retire() {
    lock.lock();
    try {
      activeParties--;
      if (paused && suspension != null) suspension.countDown();
    } finally {
      lock.unlock();
    }
  }

  public boolean awaitSuspension(long timeoutMillis) throws InterruptedException {
    CountDownLatch current;
    lock.lock();
    try {
      if (!paused) return true;
      current = suspension;
    } finally {
      lock.unlock();
    }
    return current == null || current.await(timeoutMillis, TimeUnit.MILLISECONDS);
  }
}
