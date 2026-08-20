package co.eci.snake.core;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

public final class RaceTracker {
  private final List<Snake> snakes = new ArrayList<>();
  private final ConcurrentHashMap<Snake, Integer> deathOrder = new ConcurrentHashMap<>();
  private final AtomicInteger deaths = new AtomicInteger(0);

  public synchronized void register(Snake snake) {
    snakes.add(snake);
  }

  public void recordDeath(Snake snake) {
    deathOrder.putIfAbsent(snake, deaths.incrementAndGet());
    snake.kill();
  }

  public Optional<Snake> longestAlive() {
    return snakes.stream()
        .filter(s -> !s.isDead())
        .max(Comparator.comparingInt(Snake::length));
  }

  public Optional<Snake> worstSnake() {
    return deathOrder.entrySet().stream()
        .min(Map.Entry.comparingByValue())
        .map(Map.Entry::getKey);
  }

  public int deathRank(Snake snake) {
    return deathOrder.getOrDefault(snake, 0);
  }
}
