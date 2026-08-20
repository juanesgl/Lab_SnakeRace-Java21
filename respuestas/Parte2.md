# Parte II — SnakeRace concurrente (núcleo del laboratorio)

---

## 1) Análisis de concurrencia

##### 1. Autonomía de las Serpientes mediante Hilos

El programa asigna independencia a cada serpiente delegando su ciclo de vida a un hilo de ejecución propio mediante la API de **Virtual Threads** de Java.

## Creación de Hilos

En `SnakeApp`, se genera un ejecutor liviano utilizando `Executors.newVirtualThreadPerTaskExecutor()`.

## Asignación de Tareas

Por cada serpiente en la lista `snakes`, se envía una instancia de `SnakeRunner` (que implementa `Runnable`) al ejecutor mediante `exec.submit(...)`.

## Bucle Independiente de Ejecución

Cada hilo ejecuta el método `run()` de forma asíncrona. Dentro de un ciclo `while`, la serpiente:

- Toma decisiones autónomas de dirección mediante `maybeTurn()`.
- Interactúa con el estado global mediante `board.step(snake)`.
- Gestiona su propia velocidad modificando la pausa de ejecución mediante `Thread.sleep(sleep)`.

---

##### 2. Condiciones de Carrera y Colecciones No Seguras

## Condiciones de Carrera (Race Conditions)

### Lectura/Escritura del cuerpo de la serpiente

El hilo virtual de la serpiente ejecuta `advance()`, modificando internamente la lista `body`. Al mismo tiempo, el hilo de la interfaz gráfica (**EDT de Swing**) ejecuta `snapshot()` a través de `GamePanel.paintComponent()` para redibujar la pantalla.

La lectura no sincronizada mientras se agregan o eliminan elementos puede provocar estados inconsistentes.

### Mutación concurrente de dirección

El método `turn()` puede ser invocado en paralelo por el usuario desde la UI (evento de teclado en el EDT) y por la propia serpiente desde su hilo virtual mediante `randomTurn()`.

Dado que la verificación de giros de 180° no es una operación atómica, la serpiente puede terminar en un estado de movimiento inválido.

## Colecciones y Estructuras No Seguras (Thread-Unsafe)

El cuerpo de la serpiente utiliza `ArrayDeque<Position>`.

Esta estructura no cuenta con mecanismos de sincronización interna. Si el hilo de renderizado ejecuta `new ArrayDeque<>(body)` simultáneamente con operaciones como `addFirst()` o `removeLast()` en `advance()`, pueden producirse excepciones como `ConcurrentModificationException` o inconsistencias en la estructura interna.

---

##### 3. Sincronización Innecesaria, Espera Activa e Ineficiencias

## Sincronización Innecesaria y Cuellos de Botella

### Serialización del tablero mediante `synchronized`

En la clase `Board`, el método `step()` está marcado como `synchronized`.

Al abarcar la lógica completa de movimiento, verificación de colisiones y actualización del estado bajo un único candado sobre el objeto (`this`), se fuerza a todas las serpientes a esperar para poder moverse.

Esto reduce significativamente el paralelismo real de los hilos virtuales.

### Copias defensivas en el hilo de renderizado

Métodos como `mice()`, `obstacles()` y `turbo()` en `Board` también están sincronizados y retornan nuevas colecciones, por ejemplo `new HashSet<>()`.

Al ejecutarse en cada fotograma del panel visual (aproximadamente **60 FPS**), estas operaciones generan contención innecesaria sobre el tablero y aumentan la presión sobre el recolector de basura (**GC**).

## Espera Activa y Desperdicio de Recursos

### Falsa pausa: ejecución descontrolada

`GameClock.pause()` detiene únicamente la orden de redibujado visual.

Los hilos de `SnakeRunner` no consultan la variable `GameState`, por lo que continúan ejecutando `board.step()` y modificando el estado del juego aun cuando este figura como **pausado**.

### Espera activa por reintentos en `randomEmpty()`

El método busca casillas libres mediante un ciclo `do-while` que genera posiciones aleatorias.

A medida que la cuadrícula se llena, el hilo debe realizar cada vez más intentos para encontrar una posición disponible, consumiendo ciclos de CPU innecesariamente antes de alcanzar el límite establecido por `guard`.

---

## 2) Correcciones mínimas y regiones críticas

El criterio general aplicado fue: **cada corrección es mínima y local**, utiliza mecanismos de `java.util.concurrent` en lugar de esperas activas o sondeos manuales, y sincroniza únicamente la región que realmente genera la condición de carrera. A continuación se detalla cada cambio con su riesgo asociado.

---

### 2.1. Pausa real mediante señales (`Condition`) — eliminación de la espera activa

**Archivos:** `concurrency/PauseControl.java` (nuevo), `concurrency/SnakeRunner.java`, `ui/legacy/SnakeApp.java`

**Riesgo original:** `GameClock.pause()` solo detenía el redibujado; los hilos de `SnakeRunner` ignoraban el estado del juego y seguían ejecutando `board.step()`. La solución ingenua (un ciclo `while (paused) { }` o sondear un flag con `sleep` corto) habría introducido una **espera activa**: hilos consumiendo CPU sin avanzar trabajo.

**Corrección aplicada:** se creó `PauseControl`, basado en `ReentrantLock` + `Condition`:

```java
public void awaitIfPaused() throws InterruptedException {
  lock.lock();
  try {
    while (paused) {
      resumed.await();   // el hilo queda ESTACIONADO, no gira
    }
  } finally {
    lock.unlock();
  }
}
```

Cada `SnakeRunner` invoca `pauseControl.awaitIfPaused()` al inicio de cada iteración, y `togglePause()` en la UI gobierna tanto el reloj de renderizado como esta barrera.

**Justificación:** `Condition.await()` estaciona el hilo virtual (lo saca del planificador) hasta que otro hilo invoque `signalAll()` en `resume()`. El costo de CPU de un hilo pausado es **cero**, frente al giro constante de una espera activa. El patrón "verificar condición en ciclo dentro del `await`" además protege contra despertares espurios (*spurious wakeups*), tal como exige la documentación de la API.

---

### 2.2. Ciclo de vida gestionado por el ejecutor (interrupción cooperativa)

**Archivo:** `ui/legacy/SnakeApp.java`

**Riesgo original:** los hilos virtuales se enviaban a un ejecutor local sin guardar la referencia, por lo que los bucles de las serpientes nunca terminaban de forma controlada: sobrevivían como hilos huérfanos aunque el juego estuviera cerrado.

**Corrección aplicada:** el `ExecutorService` pasó a ser campo de la clase y, al cerrar la ventana, se invoca `exec.shutdownNow()` junto con `clock.close()`:

```java
addWindowListener(new WindowAdapter() {
  @Override public void windowClosing(WindowEvent e) {
    clock.close();
    exec.shutdownNow();
  }
});
```

**Justificación:** `shutdownNow()` interrumpe los hilos usando el mecanismo estándar de la librería; el bucle de `SnakeRunner` ya era cooperativo (`isInterrupted()` + manejo de `InterruptedException` que restaura el flag). No se añadió ningún candado nuevo: la finalización se resuelve con señales de interrupción, no con estados compartidos adicionales.

---

### 2.3. Dirección atómica sin bloqueo (`AtomicReference` + CAS)

**Archivo:** `core/Snake.java`

**Riesgo original:** `turn()` hacía un *check-then-act* sobre `volatile Direction`: leer la dirección actual, evaluar si el giro es de 180° y asignar. Entre la lectura y la escritura puede interponerse otro hilo (teclado del jugador en el EDT vs. `randomTurn()` del hilo virtual), produciendo giros inválidos o perdidos. `volatile` garantiza visibilidad pero **no atomicidad** compuesta.

**Corrección aplicada:**

```java
private final AtomicReference<Direction> direction;

public void turn(Direction dir) {
  direction.updateAndGet(current -> isOpposite(current, dir) ? current : dir);
}
```

**Justificación:** `updateAndGet` ejecuta la función de decisión bajo un bucle CAS interno: la verificación anti-reversión y la asignación pasan a ser **una sola operación atómica**, sin bloqueos explícitos ni contención entre jugadores. La región crítica quedó reducida exactamente al campo que la necesitaba.

---

### 2.4. Cuerpo de la serpiente bajo monitor privado

**Archivo:** `core/Snake.java`

**Riesgo original:** `advance()` (hilo de la serpiente) mutaba un `ArrayDeque` mientras `snapshot()` (EDT, en `paintComponent`) lo copiaba y `head()` lo leía desde `Board.step()`. Al no ser thread-safe, esto provoca `ConcurrentModificationException` o lecturas de estructura interna corrupta.

**Corrección aplicada:** monitor privado `bodyLock` que cubre **solo** las tres operaciones sobre la estructura:

```java
public Deque<Position> snapshot() {
  synchronized (bodyLock) { return new ArrayDeque<>(body); }
}
```

**Justificación:** la región crítica real es exclusivamente la manipulación del deque; sincronizar métodos enteros de la serpiente (o su clase completa) habría sido un bloqueo amplio innecesario. Se usa un monitor **privado** para que ningún código externo pueda retener el candado. El orden de adquisición siempre es tablero → serpiente (nunca inverso), por lo que no hay posibilidad de *deadlock* circular. La copia defensiva en `snapshot()` ocurre dentro de la sección crítica, entregando al renderizador una vista inmutable y consistente.

---

### 2.5. Tablero: colecciones concurrentes para la lectura del render

**Archivo:** `core/Board.java`

**Riesgo original:** los accesores `mice()`, `obstacles()`, `turbo()` y `teleports()` estaban sincronizados y creaban copias defensivas completas en cada fotograma (~60 FPS). Esto generaba contención contra los hilos de juego y presión extra sobre el GC. Además, cuatro lecturas sincronizadas independientes no constituían una instantánea coherente del tablero.

**Corrección aplicada:** las colecciones internas ahora son concurrentes (`ConcurrentHashMap.newKeySet()` y `ConcurrentHashMap`) y los accesores devuelven vistas no modificables **sin copiar y sin tomar candado**:

```java
private final Set<Position> mice = ConcurrentHashMap.newKeySet();

public Set<Position> mice() { return java.util.Collections.unmodifiableSet(mice); }
```

**Justificación:** la iteración sobre colecciones concurrentes es débilmente consistente: nunca lanza `ConcurrentModificationException` y refleja un estado válido (quizá ligeramente anterior) del tablero, que es semánticamente aceptable para dibujar un fotograma. El EDT dejó de competir por el candado del tablero y desapareció la asignación de colecciones temporales por frame.

---

### 2.6. Región crítica estrecha en `step()` con `ReentrantLock`

**Archivo:** `core/Board.java`

**Riesgo original:** `step()` estaba declarado `synchronized` completo. La atomicidad entre serpientes sí es necesaria (dos serpientes que llegan a la misma casilla no deben comerse el mismo ratón dos veces), pero el candado cubría también el cálculo geométrico puro de la siguiente posición, que no toca estado compartido.

**Corrección aplicada:** el cálculo de `next` (función pura de la serpiente) se movió **fuera** del candado, y la sección crítica quedó reducida a la secuencia de verificación-mutación sobre el estado compartido, protegida por un `ReentrantLock` privado:

```java
Position next = new Position(head.x() + dir.dx, head.y() + dir.dy).wrap(width, height);

stepLock.lock();
try {
  if (obstacles.contains(next)) return MoveResult.HIT_OBSTACLE;
} finally {
  stepLock.unlock();
}
```

**Justificación:** se conserva la invariante de negocio (cada movimiento es atómico frente a los demás), pero el tiempo de retención del candado se limita a operaciones O(1) sobre colecciones. Los hilos solo se serializan durante la micro-transacción del paso, no durante el cálculo previo ni el sueño entre ticks, maximizando el paralelismo real de los hilos virtuales.

---

### 2.7. `randomEmpty()` determinista — eliminación del re-intento probabilístico

**Archivo:** `core/Board.java`

**Riesgo original:** el método usaba un `do-while` que sorteaba posiciones aleatorias hasta hallar una libre (con un contador `guard` como límite). Es una **espera activa encubierta**: a medida que el tablero se llena, el hilo quema ciclos de CPU en reintentos fallidos, y lo hace **dentro del candado del tablero**, amplificando la contención para todas las serpientes.

**Corrección aplicada:** selección determinista: se construye una vez la lista de celdas libres y se elige una uniformemente al azar; si no hay celdas libres se retorna `null` y el llamador omite el spawn:

```java
List<Position> free = new ArrayList<>(width * height);
for (int x = 0; x < width; x++)
  for (int y = 0; y < height; y++)
    if (estaLibre(new Position(x, y))) free.add(p);
return free.isEmpty() ? null : free.get(rnd.nextInt(free.size()));
```

**Justificación:** el costo pasa a ser acotado y predecible — O(W×H) sobre una cuadrícula de 35×28 = 980 celdas, ejecutado solo cuando un ratón es comido — en lugar de aleatorio y no acotado. Se elimina el giro de CPU bajo candado y el comportamiento deja de depender de la densidad de ocupación del tablero.

---

## 3) Control de ejecución seguro (UI)

El botón único `Action` se reemplazó por una máquina de estados con tres controles conceptuales — **Iniciar / Pausar / Reanudar** — y, al pausar, la UI muestra de forma consistente la **serpiente viva más larga** y la **peor serpiente** (la que primero murió). El reto de concurrencia aquí es que *la suspensión no es instantánea*: al pulsar Pausar, cada hilo virtual puede estar dormido (`Thread.sleep`, hasta 80 ms) o dentro de `board.step()`, así que hay que coordinar antes de leer el estado.

---

### 3.1. Máquina de estados de la UI: Iniciar / Pausar / Reanudar

**Archivo:** `ui/legacy/SnakeApp.java`

**Riesgo original:** el juego arrancaba solo en el constructor (`clock.start()` + envío inmediato de los runners) y el botón alternaba dos textos (`Action`/`Resume`) usando el **texto del botón como estado**, una fuente de verdad frágil y no atómica.

**Corrección aplicada:** enum explícito `UiState { STOPPED, RUNNING, PAUSED }` gobernado exclusivamente en el EDT:

```java
private void onActionButton() {
  switch (uiState) {
    case STOPPED -> startGame();   
    case RUNNING -> pauseGame();   
    case PAUSED  -> resumeGame();  
  }
}
```

**Justificación:** todas las transiciones ocurren en el EDT (listeners de Swing), por lo que la máquina de estados no necesita candados: el propio EDT serializa los eventos. El arranque diferido (`startGame()` envía los runners solo al pulsar Iniciar) garantiza que ningún hilo corra en estado STOPPED, y que `PauseControl` conozca de antemano el número exacto de participantes.

---

### 3.2. Semántica de muerte necesaria para "la peor serpiente"

**Archivos:** `core/Snake.java`, `core/RaceTracker.java` (nuevo), `concurrency/SnakeRunner.java`

**Riesgo original:** el modelo no tenía muerte: al chocar con un obstáculo la serpiente giraba al azar y seguía. Sin muertes no existe "la que primero murió" ni una carrera con sobrevivientes.

**Corrección aplicada:** chocar con un obstáculo ahora es **letal**: el runner registra la muerte y termina su bucle:

```java
if (res == Board.MoveResult.HIT_OBSTACLE) {
  tracker.recordDeath(snake);  
  break;
}
...
} finally {
  pauseControl.retire();      
}
```

`RaceTracker` asigna el orden de muerte con `AtomicInteger.incrementAndGet()` guardado en un `ConcurrentHashMap<Snake,Integer>`; `longestAlive()` filtra las vivas y maximiza `Snake::length`; `worstSnake()` toma la muerte con menor ordinal.

**Justificación:** cada serpiente tiene un **único escritor** (su propio runner): el flag `dead` es `volatile`, la longitud se lee bajo el monitor privado del cuerpo (`bodyLock`) y el mapa de muertes es concurrente. Así, cualquier lectura individual es segura en todo momento, y la coherencia *global* del resumen se resuelve con la barrera de la sección 3.3, no con bloqueos adicionales.

---

### 3.3. La suspensión no es instantánea: barrera de quiescencia

**Archivos:** `concurrency/PauseControl.java`, `ui/legacy/SnakeApp.java`

**Riesgo original:** si la UI leyera el estado justo después de `pause()`, algunos runners seguirían ejecutando pasos durante hasta un período de sleep completo: el resumen mostraría un estado "a medias" (una serpiente ya avanzó tras la foto y otra aún no llega a la barrera). Un sondeo tipo `while (!todosPausados) sleep(1)` sería además una espera activa.

**Corrección aplicada:** `PauseControl` extiende su condición con un **quórum por ciclo de pausa**: al pausar crea un `CountDownLatch(activeParties)`; cada runner lo cuenta abajo al llegar a la barrera (`awaitIfPaused()`), y un runner que muere o termina hace `retire()` (decrementa el quórum y cuenta abajo si la pausa ya estaba activa). El coordinador espera con timeout:

```java
private void pauseGame() {
  uiState = UiState.PAUSED;
  actionButton.setText("Reanudar");
  clock.pause();
  pauseControl.pause();                    
  Thread.ofVirtual().start(() -> {       
    try {
      pauseControl.awaitSuspension(1500);  
    } catch (InterruptedException ie) {
      Thread.currentThread().interrupt();
    }
    SwingUtilities.invokeLater(gamePanel::repaint);  // 4) pintar estable
  });
}
```

**Justificación:** cuando el latch llega a cero hay garantía de **quiescencia**: ningún runner vivo puede estar dentro de `step()` — todos están estacionados en la barrera o retirados — por lo que el estado del juego está congelado y toda lectura agregada es coherente. La espera se hace en un hilo virtual aparte para **no bloquear jamás el EDT** (la UI sigue respondiendo; si el usuario reanuda antes de alcanzar la cuiescencia, `awaitSuspension` retorna y el repintado pendiente simplemente muestra el estado vivo). El timeout acota el peor caso ante cualquier anomalía. Se usa `CountDownLatch` (one-shot por ciclo) en lugar de `Phaser` porque el quórum se recrea en cada pausa y los miembros solo se retiran, nunca se re-registran.

---

### 3.4. Resumen sin tearing en la barra de estado

**Archivo:** `ui/legacy/SnakeApp.java` (`GamePanel`)

**Riesgo original:** dibujar el resumen leyendo datos hilo por hilo puede combinar momentos temporales distintos (*tearing*): p. ej., longitud de la serpiente A posterior a la pausa con longitud de B anterior.

**Corrección aplicada:** `GamePanel` recibe un `Supplier<String>` de estado y lo pinta en la franja inferior reservada (+40 px):

```text
Estado: PAUSED | Más larga viva: J1 (long. 12) | Peor: J2 (murió 1º)
```

**Justificación:** el texto se construye durante `paintComponent` (EDT) consultando `RaceTracker`. En PAUSED esa lectura ocurre **después** de la barrera de quiescencia (sección 3.3), por lo que refleja una instantánea global consistente; además, como tanto el repintado post-pausa como un hipotético `resume()` se serializan en el EDT, no puede mostrarse un resumen mientras los hilos ya corren. Durante RUNNING el marcador se recalcula por fotograma y puede estar ligeramente desfasado (lecturas débilmente consistentes), lo cual es aceptable: el valor autoritativo es el capturado al pausar.

---

## 4) Robustez bajo carga

Para esta parte se hizo la velocidad y la población configurables por propiedades de sistema, se construyó un **arnés de estrés automatizado** (`src/test/java/co/eci/snake/stress/LoadStressTest.java`) que ejercita los mismos caminos de concurrencia que la UI real pero sin Swing, y se corrió con **25 serpientes a velocidad ~40×**. El arnés encontró **un bug real de spawn** que solo se manifiesta con N alto, documentado en 4.3.

---

### 4.1. Población y velocidad configurables

**Archivos:** `ui/legacy/SnakeApp.java`, `concurrency/SnakeRunner.java`

`SnakeApp` ya leía `-Dsnakes=N`; ahora `SnakeRunner` también lee el ritmo base:

```java
this.baseSleepMs = Integer.getInteger("snake.baseSleepMs", 80);
this.turboSleepMs = Integer.getInteger("snake.turboSleepMs", 40);
```

Ejecución bajo carga extrema:

```bash
mvn exec:java -Dsnakes=25 -Dsnake.baseSleepMs=2 -Dsnake.turboSleepMs=1
```

**Justificación:** los valores por defecto no cambian (80/40 ms); las propiedades permiten llevar el sistema al régimen donde las carreras se manifiestan (cientos de pasos por segundo, 25 escritores concurrentes sobre el tablero) sin tocar código.

---

### 4.2. El arnés de estrés

**Archivo:** `src/test/java/co/eci/snake/stress/LoadStressTest.java`

Reproduce fielmente los cuatro actores concurrentes del juego:

| Actor | Equivalente en el juego | Carga |
|-------|------------------------|-------|
| 25 `SnakeRunner` en hilos virtuales | hilos de serpientes | paso cada 2 ms (turbo 1 ms) ≈ **40× velocidad normal** |
| 2 "martillos de teclado" | listeners del EDT | ~220 000 giros concurrentes vía `turn()` (CAS sobre dirección) |
| 1 "simulador de render" | `paintComponent` | 4 100+ fotogramas: itera ratones/obstáculos/turbos/teleports y `snapshot()` de las 25 serpientes mientras todo muta |
| Ciclos de pausa/reanudar | botón Pausar/Reanudar | 12 ciclos en 8 s, cada uno esperando la **barrera de quiescencia** (3.3) antes de verificar |

Durante los ciclos de pausa se ejecutan verificaciones **estrictas** (estado congelado garantizado); durante el render simulado, verificaciones estructurales continuas.

---

### 4.3. Bug encontrado por la prueba: spawn fuera del tablero con N alto

**Síntoma:** la primera corrida falló con `Posición fuera del tablero: Position[x=35, y=24]` (el tablero es 35×28, coordenadas válidas 0..34).

**Causa raíz:** precedencia de operadores en la fórmula de spawn heredada del código original:

```java
int x = 2 + (i * 3) % board.width();   // evalúa como 2 + ((i*3) % width)
```

Con `i = 11`: `2 + (33 % 35) = 35` → **serpiente nace fuera del tablero**. Con N ≤ 10 nunca ocurre (los índices pequeños no alcanzan el límite); con `-Dsnakes=20+` aparece de inmediato. Es exactamente el tipo de defecto que la Parte 4 busca: latente hasta que la carga lo expone.

**Corrección:** parentizar explícitamente en `SnakeApp` (y en el arnés):

```java
int x = (2 + (i * 3)) % board.width();
int y = (2 + (i * 2)) % board.height();
```

**Lección:** ninguna cantidad de sincronización corrige un dato inválido de nacimiento; las invariantes de dominio ("toda posición está dentro del tablero") deben validarse también en los bordes de creación, no solo en los caminos concurrentes.

---

### 4.4. Invariantes verificadas

**En cuiescencia (pausa confirmada por el quórum — lectura globalmente coherente):**

1. `length() == snapshot().size()` para todas las serpientes (coherencia cuerpo/longitud).
2. Todas las posiciones de todos los cuerpos dentro de `[0,W)×[0,H)`.
3. Serpientes muertas **congeladas**: cabeza idéntica entre ciclos consecutivos (no hay "zombis" que sigan avanzando).
4. Serpientes vivas **avanzaron** entre ciclos (la suspensión no deja hilos estancados silenciosamente).
5. Órdenes de muerte únicos y positivos; `worstSnake()` coincide con el mínimo ordinal; `longestAlive()` coincide con el máximo real y nunca está muerta.
6. Teleports: exactamente 2 pares y mapeo **involutivo** (`tp.get(tp.get(a)) == a`).
7. Ratones/obstáculos/turbos dentro de la capacidad física del tablero.

**En cada fotograma simulado (lecturas débilmente consistentes, como el EDT real):**

8. Ninguna iteración sobre colecciones vivas lanza `ConcurrentModificationException`.
9. Cuerpos nunca vacíos ni con posiciones fuera del tablero.
10. Agregados de `RaceTracker` (`longestAlive`, `worstSnake`) nunca fallan ni devuelven muertas como "vivas más largas".

**Anti-deadlock:** tras `shutdownNow()`, `awaitTermination(15 s)` confirma que los 25 runners terminan limpios (la interrupción atraviesa `Condition.await`, `CountDownLatch.await` y `Thread.sleep`). Tres corridas completas consecutivas en verde.

---

### 4.5. Teleports y turbo: ¿introducen carreras?

Análisis regla por regla bajo carga:

- **Teleports:** el mapa se construye una vez en el constructor y **nunca muta** después; los runners lo reciben mediante publicación segura (`submit()` establece happens-before). Las lecturas están libres de carrera por construcción; la involutividad verificada en cada ciclo garantiza que ningún teleport quedó apuntando a un destino inexistente. El salto ocurre **dentro** de `stepLock`, así que dos serpientes que llegan simultáneamente al mismo portal se serializan: ambas cruzan, en orden total bien definido.
- **Consumo de ítems:** `mice.remove(next)` / `turbo.remove(next)` son atómicos respecto de otras serpientes porque toda la transacción del paso está bajo `stepLock` (2.6): **dos serpientes no pueden comerse el mismo ratón/turbo**, y el respawn posterior también es atómico frente a terceros.
- **Turbo (efecto temporal):** `turboTicks` vive en el runner, es estado **single-writer** (solo su dueño lo lee/escribe); no hay compartición, luego no hay carrera. La velocidad resultante solo afecta su propio ritmo de `sleep`.
- **Respawn cuando el tablero se llena:** `randomEmpty()` determinista retorna `null` si no hay celdas libres y el llamador omite el alta (2.7): sin excepciones ni bucles de reintento aun con 25 serpientes engordando y obstáculos creciendo (observado: 4 → 18 obstáculos durante el estrés).

---

### 4.6. Resultados

Tres corridas consecutivas de `mvn test` en verde (extracto):

```text
STRESS OK: serpientes=25, ciclos pausa=12, frames simulados=4146,
           giros=225325, muertes=25, obstaculos=18, ratones=6
STRESS OK: serpientes=25, ciclos pausa=12, frames simulados=4114, ...
STRESS OK: serpientes=25, ciclos pausa=12, frames simulados=4095, ...
```

Sin `ConcurrentModificationException`, sin lecturas inconsistentes, sin deadlocks, sin zombis, con reglas de teleports/turbo íntegras.

---


