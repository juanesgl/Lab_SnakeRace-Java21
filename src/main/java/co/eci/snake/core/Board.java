package co.eci.snake.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.ReentrantLock;

public final class Board {
  private final int width;
  private final int height;

  private final Set<Position> mice = ConcurrentHashMap.newKeySet();
  private final Set<Position> obstacles = ConcurrentHashMap.newKeySet();
  private final Set<Position> turbo = ConcurrentHashMap.newKeySet();
  private final Map<Position, Position> teleports = new ConcurrentHashMap<>();

  private final ReentrantLock stepLock = new ReentrantLock();

  public enum MoveResult { MOVED, ATE_MOUSE, HIT_OBSTACLE, ATE_TURBO, TELEPORTED }

  public Board(int width, int height) {
    if (width <= 0 || height <= 0) throw new IllegalArgumentException("Board dimensions must be positive");
    this.width = width;
    this.height = height;
    for (int i=0;i<6;i++) mice.add(randomEmpty());
    for (int i=0;i<4;i++) obstacles.add(randomEmpty());
    for (int i=0;i<3;i++) turbo.add(randomEmpty());
    createTeleportPairs(2);
  }

  public int width() { return width; }
  public int height() { return height; }

  public Set<Position> mice() { return java.util.Collections.unmodifiableSet(mice); }
  public Set<Position> obstacles() { return java.util.Collections.unmodifiableSet(obstacles); }
  public Set<Position> turbo() { return java.util.Collections.unmodifiableSet(turbo); }
  public Map<Position, Position> teleports() { return java.util.Collections.unmodifiableMap(teleports); }

  public MoveResult step(Snake snake) {
    Objects.requireNonNull(snake, "snake");
    var head = snake.head();
    var dir = snake.direction();
    Position next = new Position(head.x() + dir.dx, head.y() + dir.dy).wrap(width, height);

    stepLock.lock();
    try {
      if (obstacles.contains(next)) return MoveResult.HIT_OBSTACLE;

      boolean teleported = false;
      Position target = teleports.get(next);
      if (target != null) {
        next = target;
        teleported = true;
      }

      boolean ateMouse = mice.remove(next);
      boolean ateTurbo = turbo.remove(next);

      snake.advance(next, ateMouse);

      if (ateMouse) {
        Position m = randomEmpty();
        if (m != null) mice.add(m);
        Position o = randomEmpty();
        if (o != null) obstacles.add(o);
        if (ThreadLocalRandom.current().nextDouble() < 0.2) {
          Position t = randomEmpty();
          if (t != null) turbo.add(t);
        }
      }

      if (ateTurbo) return MoveResult.ATE_TURBO;
      if (ateMouse) return MoveResult.ATE_MOUSE;
      if (teleported) return MoveResult.TELEPORTED;
      return MoveResult.MOVED;
    } finally {
      stepLock.unlock();
    }
  }

  private void createTeleportPairs(int pairs) {
    for (int i=0;i<pairs;i++) {
      Position a = randomEmpty();
      Position b = randomEmpty();
      teleports.put(a, b);
      teleports.put(b, a);
    }
  }

  private Position randomEmpty() {
    List<Position> free = new ArrayList<>(width * height);
    for (int x = 0; x < width; x++) {
      for (int y = 0; y < height; y++) {
        Position p = new Position(x, y);
        if (!mice.contains(p) && !obstacles.contains(p) && !turbo.contains(p) && !teleports.containsKey(p)) {
          free.add(p);
        }
      }
    }
    if (free.isEmpty()) return null;
    return free.get(ThreadLocalRandom.current().nextInt(free.size()));
  }
}
