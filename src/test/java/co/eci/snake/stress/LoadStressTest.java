package co.eci.snake.stress;

import co.eci.snake.concurrency.PauseControl;
import co.eci.snake.concurrency.SnakeRunner;
import co.eci.snake.core.Board;
import co.eci.snake.core.Direction;
import co.eci.snake.core.Position;
import co.eci.snake.core.RaceTracker;
import co.eci.snake.core.Snake;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LoadStressTest {

  private static final int WIDTH = 35;
  private static final int HEIGHT = 28;
  private static final int SNAKES = 25;
  private static final long RUN_MILLIS = 8_000;
  private static final int BASE_SLEEP = 2;
  private static final int TURBO_SLEEP = 1;

  @Test
  void survivesHighConcurrencyWithoutCorruptionOrDeadlock() throws Exception {
    System.setProperty("snake.baseSleepMs", String.valueOf(BASE_SLEEP));
    System.setProperty("snake.turboSleepMs", String.valueOf(TURBO_SLEEP));

    Board board = new Board(WIDTH, HEIGHT);
    RaceTracker tracker = new RaceTracker();
    List<Snake> snakes = new ArrayList<>();
    for (int i = 0; i < SNAKES; i++) {
      var s = Snake.of((2 + (i * 3)) % board.width(), (2 + (i * 2)) % board.height(),
          Direction.values()[i % Direction.values().length]);
      snakes.add(s);
      tracker.register(s);
    }
    PauseControl pauseControl = new PauseControl(snakes.size());

    AtomicReference<Throwable> renderFailure = new AtomicReference<>();
    AtomicReference<Throwable> hammerFailure = new AtomicReference<>();
    AtomicLong frames = new AtomicLong();
    AtomicLong turns = new AtomicLong();
    AtomicBoolean running = new AtomicBoolean(true);

    ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor();
    snakes.forEach(s -> exec.submit(new SnakeRunner(s, board, pauseControl, tracker)));

    Thread renderer = new Thread(() -> {
      try {
        while (running.get()) {
          frameReads(board, snakes, tracker);
          frames.incrementAndGet();
          Thread.sleep(1);
        }
      } catch (InterruptedException ie) {
        Thread.currentThread().interrupt();
      } catch (Throwable t) {
        renderFailure.compareAndSet(null, t);
      }
    });
    renderer.start();

    List<Thread> hammers = new ArrayList<>();
    for (int h = 0; h < 2; h++) {
      Thread t = new Thread(() -> {
        try {
          var dirs = Direction.values();
          while (running.get()) {
            for (Snake s : snakes) {
              s.turn(dirs[ThreadLocalRandom.current().nextInt(dirs.length)]);
              turns.incrementAndGet();
            }
            Thread.sleep(1);
          }
        } catch (InterruptedException ie) {
          Thread.currentThread().interrupt();
        } catch (Throwable t2) {
          hammerFailure.compareAndSet(null, t2);
        }
      });
      t.start();
      hammers.add(t);
    }

    long deadline = System.currentTimeMillis() + RUN_MILLIS;
    int cycles = 0;
    Map<Snake, Position> prevHeads = new HashMap<>();
    Set<Snake> prevDead = new HashSet<>();

    while (System.currentTimeMillis() < deadline) {
      Thread.sleep(700);
      pauseControl.pause();
      assertTrue(pauseControl.awaitSuspension(2000),
          "Quiescencia no alcanzada: runner perdido o deadlock");
      cycles++;
      verifyStrict(board, snakes, tracker);

      for (Snake s : snakes) {
        Position cur = s.head();
        Position prev = prevHeads.put(s, cur);
        boolean wasDead = prevDead.contains(s);
        if (prev != null) {
          if (wasDead) {
            assertEquals(prev, cur, "Serpiente muerta se movio (zombie): " + s);
          } else if (!s.isDead()) {
            assertNotEquals(prev, cur, "Serpiente viva no avanzo entre ciclos");
          }
        }
        if (s.isDead()) {
          prevDead.add(s);
        }
      }
      pauseControl.resume();
    }

    running.set(false);
    renderer.join(3000);
    for (Thread h : hammers) {
      h.join(3000);
    }

    exec.shutdownNow();
    assertTrue(exec.awaitTermination(15, TimeUnit.SECONDS),
        "Los runners no terminaron tras shutdownNow: posible deadlock");

    assertNull(renderFailure.get(), "Fallo en el simulador de render: " + renderFailure.get());
    assertNull(hammerFailure.get(), "Fallo en martillo de teclado: " + hammerFailure.get());

    verifyStrict(board, snakes, tracker);

    long deaths = snakes.stream().filter(Snake::isDead).count();
    System.out.printf(
        "STRESS OK: serpientes=%d, ciclos pausa=%d, frames simulados=%d, giros=%d, muertes=%d, obstaculos=%d, ratones=%d%n",
        SNAKES, cycles, frames.get(), turns.get(), deaths,
        board.obstacles().size(), board.mice().size());
  }

  private void verifyStrict(Board board, List<Snake> snakes, RaceTracker tracker) {
    var tp = board.teleports();
    assertEquals(4, tp.size(), "Los teleports deben mantener sus 2 pares");
    tp.forEach((a, b) -> assertEquals(a, tp.get(b),
        "Mapeo de teleport no involutivo: " + a + "->" + b));

    int cells = WIDTH * HEIGHT;
    assertTrue(board.mice().size() <= cells, "Ratones fuera de rango");
    assertTrue(board.obstacles().size() <= cells, "Obstaculos fuera de rango");
    assertTrue(board.turbo().size() <= cells, "Turbos fuera de rango");

    Set<Integer> ranks = new HashSet<>();
    int maxAlive = -1;
    for (Snake s : snakes) {
      var snap = s.snapshot();
      assertFalse(snap.isEmpty(), "Cuerpo vacio");
      assertEquals(s.length(), snap.size(),
          "length() y snapshot() discreparon en cuiescencia");
      for (Position p : snap) {
        assertTrue(p.x() >= 0 && p.x() < WIDTH && p.y() >= 0 && p.y() < HEIGHT,
            "Posicion fuera del tablero: " + p);
      }
      if (s.isDead()) {
        int r = tracker.deathRank(s);
        assertTrue(r > 0, "Muerte sin orden registrado");
        assertTrue(ranks.add(r), "Orden de muerte duplicado: " + r);
      } else {
        maxAlive = Math.max(maxAlive, s.length());
      }
    }

    var longest = tracker.longestAlive();
    if (longest.isPresent()) {
      assertFalse(longest.get().isDead(), "longestAlive devolvio una muerta");
      assertEquals(maxAlive, longest.get().length(),
          "longestAlive no coincide con el maximo real");
    } else {
      assertEquals(-1, maxAlive, "Hay vivas pero longestAlive esta vacio");
    }

    var worst = tracker.worstSnake();
    if (worst.isPresent()) {
      int minRank = snakes.stream()
          .filter(Snake::isDead)
          .mapToInt(tracker::deathRank)
          .min()
          .orElse(0);
      assertEquals(minRank, tracker.deathRank(worst.get()),
          "worstSnake no es la que primero murio");
    }
  }

  private void frameReads(Board board, List<Snake> snakes, RaceTracker tracker) {
    var tp = board.teleports();
    tp.forEach((a, b) -> {
      if (tp.get(b) == null) {
        throw new AssertionError("Teleport roto durante el render");
      }
    });
    int occupied = board.mice().size() + board.obstacles().size() + board.turbo().size();
    if (occupied > WIDTH * HEIGHT) {
      throw new AssertionError("Ocupacion imposible del tablero: " + occupied);
    }
    for (Snake s : snakes) {
      var snap = s.snapshot();
      if (snap.isEmpty()) {
        throw new AssertionError("Cuerpo vacio durante el render");
      }
      for (Position p : snap) {
        if (p.x() < 0 || p.x() >= WIDTH || p.y() < 0 || p.y() >= HEIGHT) {
          throw new AssertionError("Posicion fuera del tablero durante el render: " + p);
        }
      }
      s.length();
      tracker.deathRank(s);
    }
    tracker.longestAlive();
    tracker.worstSnake();
  }
}
