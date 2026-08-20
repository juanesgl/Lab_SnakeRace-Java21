package co.eci.snake.core;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.atomic.AtomicReference;

public final class Snake {
  private final Deque<Position> body = new ArrayDeque<>();
  private final Object bodyLock = new Object();
  private final AtomicReference<Direction> direction;
  private int maxLength = 5;
  private volatile boolean dead;

  private Snake(Position start, Direction dir) {
    body.addFirst(start);
    this.direction = new AtomicReference<>(dir);
  }

  public static Snake of(int x, int y, Direction dir) {
    return new Snake(new Position(x, y), dir);
  }

  public Direction direction() { return direction.get(); }

  public void turn(Direction dir) {
    direction.updateAndGet(current ->
        isOpposite(current, dir) ? current : dir);
  }

  private static boolean isOpposite(Direction a, Direction b) {
    return (a == Direction.UP && b == Direction.DOWN) ||
        (a == Direction.DOWN && b == Direction.UP) ||
        (a == Direction.LEFT && b == Direction.RIGHT) ||
        (a == Direction.RIGHT && b == Direction.LEFT);
  }

  public Position head() {
    synchronized (bodyLock) {
      return body.peekFirst();
    }
  }

  public Deque<Position> snapshot() {
    synchronized (bodyLock) {
      return new ArrayDeque<>(body);
    }
  }

  public void advance(Position newHead, boolean grow) {
    synchronized (bodyLock) {
      body.addFirst(newHead);
      if (grow) maxLength++;
      while (body.size() > maxLength) body.removeLast();
    }
  }

  public int length() {
    synchronized (bodyLock) {
      return body.size();
    }
  }

  public boolean isDead() { return dead; }

  public void kill() { dead = true; }
}
