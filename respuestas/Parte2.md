# Parte II — SnakeRace concurrente (núcleo del laboratorio)

---

## 1) Análisis de concurrencia

##### 1. Cómo le damos autonomía a cada serpiente

Cada serpiente se mueve por su cuenta porque su ciclo de vida completo corre en un hilo propio, usando la API de **Virtual Threads** de Java 21.

## Creación de los hilos

En `SnakeApp` se crea un ejecutor liviano con `Executors.newVirtualThreadPerTaskExecutor()`.

## Asignación de tareas

Por cada serpiente de la lista `snakes` se manda una instancia de `SnakeRunner` (que implementa `Runnable`) al ejecutor, con `exec.submit(...)`.

## El bucle de cada serpiente

Cada hilo corre el `run()` de forma independiente de los demás. Dentro de un `while`, la serpiente:

- Decide si gira o no, de forma autónoma, con `maybeTurn()`.
- Interactúa con el estado global llamando a `board.step(snake)`.
- Controla su propia velocidad con `Thread.sleep(sleep)`.

---

##### 2. Condiciones de carrera y colecciones no seguras que encontramos

## Condiciones de carrera

### Lectura/escritura del cuerpo de la serpiente

El hilo de la serpiente ejecuta `advance()`, que modifica la lista `body`. Al mismo tiempo, el hilo de la interfaz gráfica (el EDT de Swing) llama a `snapshot()` desde `GamePanel.paintComponent()` para poder dibujar el tablero. Si esa lectura no está sincronizada con las modificaciones, se puede terminar leyendo un estado a medias.

### Cambios de dirección en paralelo

El método `turn()` lo puede llamar tanto el jugador desde el teclado (evento del EDT) como la propia serpiente desde su hilo, a través de `randomTurn()`. Como la verificación de "no permitir un giro de 180°" no es una sola operación atómica, dos llamadas casi simultáneas pueden dejar a la serpiente con un movimiento inválido.

## Colecciones que no eran thread-safe

El cuerpo de la serpiente se guardaba en un `ArrayDeque<Position>`, que no tiene ningún tipo de sincronización interna. Si el hilo de renderizado hace `new ArrayDeque<>(body)` justo cuando el hilo de la serpiente está en medio de un `addFirst()` o un `removeLast()` dentro de `advance()`, el resultado puede ser una `ConcurrentModificationException` o, peor, una estructura interna corrupta.

---

##### 3. Sincronización de más, espera activa y otras ineficiencias

## Sincronización más amplia de lo necesario

### `step()` serializaba todo el tablero

En `Board`, el método `step()` estaba marcado completo como `synchronized`. Como ahí adentro se hacía todo —cálculo del movimiento, revisión de colisiones y actualización del estado— con un solo candado sobre `this`, cada serpiente tenía que esperar su turno para moverse aunque su movimiento no tuviera nada que ver con el de las demás. Eso le quitaba bastante paralelismo real a los hilos virtuales.

### Copias defensivas en cada frame

Métodos como `mice()`, `obstacles()` y `turbo()` en `Board` también estaban sincronizados y devolvían colecciones nuevas (`new HashSet<>()`, por ejemplo) cada vez que se llamaban. Como el panel los llama en cada fotograma (más o menos a 60 FPS), esto generaba contención innecesaria sobre el tablero y le metía presión extra al recolector de basura.

## Espera activa y CPU desperdiciada

### Una pausa que en realidad no pausaba nada

`GameClock.pause()` únicamente detenía el redibujado. Los `SnakeRunner` nunca consultaban el `GameState`, así que seguían llamando a `board.step()` y moviendo serpientes aunque la UI mostrara todo "pausado".

### Reintentos en `randomEmpty()`

Este método buscaba una casilla libre con un `do-while` que iba probando posiciones al azar. A medida que el tablero se llena, cada vez cuesta más encontrar una casilla vacía, así que el hilo termina gastando ciclos de CPU en intentos fallidos antes de toparse con el límite (`guard`).

---

## 2) Correcciones mínimas y regiones críticas

La idea general que seguimos en todos los cambios fue la misma: tocar lo mínimo necesario, usar herramientas de `java.util.concurrent` en vez de banderas revisadas a mano, y sincronizar solo la parte que de verdad genera la condición de carrera (nada de candados "por si acaso"). Abajo va cada cambio con el riesgo que resolvía.

---

### 2.1. Pausa real con `Condition` — se acabó la espera activa

**Archivos:** `concurrency/PauseControl.java` (nuevo), `concurrency/SnakeRunner.java`, `ui/legacy/SnakeApp.java`

**El problema:** `GameClock.pause()` solo apagaba el redibujado, mientras los `SnakeRunner` seguían llamando `board.step()` sin enterarse de nada. La solución fácil hubiera sido algo como `while (paused) { }` o sondear un flag con `sleep` corto, pero eso es justo la espera activa que queríamos evitar: hilos girando sin avanzar trabajo real, solo quemando CPU.

**Qué hicimos:** creamos `PauseControl`, apoyado en un `ReentrantLock` con su `Condition`:

```java
public void awaitIfPaused() throws InterruptedException {
  lock.lock();
  try {
    while (paused) {
      resumed.await();   // el hilo queda estacionado, no gira en vacío
    }
  } finally {
    lock.unlock();
  }
}
```

Cada `SnakeRunner` llama a `pauseControl.awaitIfPaused()` al empezar cada vuelta de su ciclo, y `togglePause()` en la UI controla tanto el reloj de renderizado como esta barrera.

**Por qué funciona:** `Condition.await()` saca al hilo del planificador hasta que otro hilo llame `signalAll()` en `resume()`. Un hilo pausado así cuesta CPU cero, comparado con el gasto constante de una espera activa. Además, comprobar la condición dentro de un `while` (y no de un `if`) nos protege de los despertares espurios, tal como recomienda la documentación de la API.

---

### 2.2. El ejecutor administra el ciclo de vida de los hilos

**Archivo:** `ui/legacy/SnakeApp.java`

**El problema:** los hilos virtuales se mandaban a un ejecutor local sin guardar la referencia a ese ejecutor. Como consecuencia, no había manera controlada de terminar los bucles de las serpientes: si el juego se cerraba, esos hilos podían quedar corriendo huérfanos.

**Qué hicimos:** el `ExecutorService` pasó a ser un campo de la clase, y al cerrar la ventana llamamos a `exec.shutdownNow()` junto con `clock.close()`:

```java
addWindowListener(new WindowAdapter() {
  @Override public void windowClosing(WindowEvent e) {
    clock.close();
    exec.shutdownNow();
  }
});
```

**Por qué funciona:** `shutdownNow()` interrumpe los hilos por el mecanismo estándar de la librería, y el bucle de `SnakeRunner` ya estaba escrito de forma cooperativa (revisa `isInterrupted()` y maneja `InterruptedException` restaurando el flag). No hicimos falta ningún candado nuevo para esto: basta con la señal de interrupción.

---

### 2.3. Dirección sin candado, con `AtomicReference` y CAS

**Archivo:** `core/Snake.java`

**El problema:** `turn()` hacía un *leer-y-luego-decidir* sobre una `Direction volatile`: leía la dirección actual, revisaba si el giro pedido era de 180° y, si no, la asignaba. Entre esa lectura y esa escritura se podía meter otro hilo (el teclado del jugador desde el EDT contra `randomTurn()` desde el hilo virtual de la serpiente), y el resultado era un giro inválido o simplemente perdido. `volatile` nos daba visibilidad entre hilos, pero no hacía atómica esa secuencia de leer-decidir-escribir.

**Qué hicimos:**

```java
private final AtomicReference<Direction> direction;

public void turn(Direction dir) {
  direction.updateAndGet(current -> isOpposite(current, dir) ? current : dir);
}
```

**Por qué funciona:** `updateAndGet` corre la función de decisión dentro de un ciclo CAS interno, así que la verificación anti-reversa y la asignación quedan como una sola operación atómica, sin candados explícitos ni que un jugador tenga que esperar al otro. La región crítica terminó siendo exactamente el campo que la necesitaba, ni un poco más.

---

### 2.4. El cuerpo de la serpiente, bajo su propio candado privado

**Archivo:** `core/Snake.java`

**El problema:** `advance()` (desde el hilo de la serpiente) mutaba el `ArrayDeque`, mientras `snapshot()` (desde el EDT, en `paintComponent`) lo copiaba y `head()` lo leía desde `Board.step()`. Como el `ArrayDeque` no es thread-safe, esto era una receta directa para `ConcurrentModificationException` o para dejar la estructura interna corrupta.

**Qué hicimos:** un monitor privado, `bodyLock`, que cubre únicamente las tres operaciones que tocan el deque:

```java
public Deque<Position> snapshot() {
  synchronized (bodyLock) { return new ArrayDeque<>(body); }
}
```

**Por qué funciona:** la región crítica real es solo la manipulación del deque; sincronizar métodos completos de `Snake` (o toda la clase) hubiera sido bloquear de más sin necesidad. Usamos un candado privado justamente para que ningún código externo pueda quedárselo. El orden de adquisición siempre va de tablero a serpiente, nunca al revés, así que no hay forma de que se arme un deadlock circular entre ambos. La copia dentro de `snapshot()` se hace adentro de la sección crítica, para que el renderizador reciba una vista consistente y ya inmutable.

---

### 2.5. Colecciones concurrentes en el tablero, para que el render no compita por el candado

**Archivo:** `core/Board.java`

**El problema:** los accesores `mice()`, `obstacles()`, `turbo()` y `teleports()` estaban sincronizados y armaban una copia defensiva completa en cada frame (unos 60 por segundo). Eso generaba contención contra los hilos de las serpientes y le metía trabajo extra al garbage collector. Y encima, cuatro lecturas sincronizadas por separado ni siquiera garantizaban una foto coherente del tablero completo.

**Qué hicimos:** cambiamos las colecciones internas a versiones concurrentes (`ConcurrentHashMap.newKeySet()` y `ConcurrentHashMap`), y los accesores ahora devuelven vistas no modificables sin copiar nada y sin tomar ningún candado:

```java
private final Set<Position> mice = ConcurrentHashMap.newKeySet();

public Set<Position> mice() { return java.util.Collections.unmodifiableSet(mice); }
```

**Por qué funciona:** iterar sobre una colección concurrente es débilmente consistente: nunca lanza `ConcurrentModificationException` y siempre refleja un estado válido del tablero (aunque sea un instante anterior), lo cual es perfectamente aceptable para pintar un frame. El EDT dejó de pelear por el candado del tablero, y desaparecieron las colecciones temporales que se creaban en cada frame.

---

### 2.6. Una región crítica angosta en `step()`, con `ReentrantLock`

**Archivo:** `core/Board.java`

**El problema:** `step()` era `synchronized` completo. Sí necesitamos atomicidad entre serpientes —dos que llegan al mismo tiempo a la misma casilla no se pueden comer el mismo ratón dos veces—, pero el candado también cubría el cálculo geométrico de la siguiente posición, que es puro cómputo y no toca nada compartido.

**Qué hicimos:** movimos el cálculo de `next` (una función pura, solo depende de la serpiente) fuera del candado, y dejamos la sección crítica limitada a la parte que sí verifica y muta estado compartido, protegida con un `ReentrantLock` privado:

```java
Position next = new Position(head.x() + dir.dx, head.y() + dir.dy).wrap(width, height);

stepLock.lock();
try {
  if (obstacles.contains(next)) return MoveResult.HIT_OBSTACLE;
} finally {
  stepLock.unlock();
}
```

**Por qué funciona:** se mantiene la regla de negocio (cada movimiento sigue siendo atómico respecto a los demás), pero el candado se retiene solo durante operaciones O(1) sobre colecciones. Los hilos se serializan únicamente durante esa micro-transacción, no durante el cálculo previo ni el sueño entre ticks, así que el paralelismo real de los hilos virtuales queda mucho mejor aprovechado.

---

### 2.7. `randomEmpty()` determinista — nada de reintentos al azar

**Archivo:** `core/Board.java`

**El problema:** el método hacía un `do-while` que sorteaba posiciones al azar hasta encontrar una libre, con un contador `guard` como tope. Es, básicamente, una espera activa disfrazada: mientras más lleno está el tablero, más intentos fallidos hace el hilo, y encima los hace dentro del candado del tablero, así que la contención le pega a todas las serpientes, no solo a la que está buscando espacio.

**Qué hicimos:** una selección determinista. Construimos una vez la lista de celdas libres y elegimos una al azar entre esas; si no queda ninguna libre, devolvemos `null` y el que llamó simplemente se salta el spawn:

```java
List<Position> free = new ArrayList<>(width * height);
for (int x = 0; x < width; x++)
  for (int y = 0; y < height; y++)
    if (estaLibre(new Position(x, y))) free.add(p);
return free.isEmpty() ? null : free.get(rnd.nextInt(free.size()));
```

**Por qué funciona:** el costo queda acotado y predecible —O(W×H) sobre una cuadrícula de 35×28, es decir 980 celdas, y solo se ejecuta cuando un ratón se come— en vez de ser aleatorio y sin techo. Se elimina el giro de CPU adentro del candado, y el comportamiento ya no depende de qué tan lleno esté el tablero.

---

## 3) Control de ejecución seguro (UI)

Cambiamos el botón único `Action` por una máquina de estados con tres controles conceptuales —Iniciar, Pausar y Reanudar— y, al pausar, la UI muestra de forma consistente la serpiente viva más larga y la peor serpiente (la que murió primero). El reto de concurrencia acá es que la suspensión no es instantánea: cuando se pulsa Pausar, cada hilo puede estar dormido en `Thread.sleep` (hasta 80 ms) o metido adentro de `board.step()`, así que hay que coordinar antes de leer cualquier estado.

---

### 3.1. Máquina de estados de la UI

**Archivo:** `ui/legacy/SnakeApp.java`

**El problema:** el juego arrancaba solo dentro del constructor (`clock.start()` más el envío inmediato de todos los runners), y el botón alternaba entre dos textos ("Action" y "Resume") usando ese mismo texto como fuente de verdad del estado. Es frágil y no es una operación atómica.

**Qué hicimos:** un enum explícito, `UiState { STOPPED, RUNNING, PAUSED }`, manejado siempre desde el EDT:

```java
private void onActionButton() {
  switch (uiState) {
    case STOPPED -> startGame();   
    case RUNNING -> pauseGame();   
    case PAUSED  -> resumeGame();  
  }
}
```

**Por qué funciona:** todas las transiciones pasan por el EDT (los listeners de Swing), así que la máquina de estados no necesita ningún candado propio: el EDT ya serializa los eventos por su cuenta. Como el arranque queda diferido (`startGame()` es el que manda los runners, solo cuando se aprieta Iniciar), nunca hay un hilo corriendo mientras el estado sigue en STOPPED, y `PauseControl` ya sabe de antemano cuántos participantes va a tener que coordinar.

---

### 3.2. Para que exista "la peor serpiente" hace falta que las serpientes puedan morir

**Archivos:** `core/Snake.java`, `core/RaceTracker.java` (nuevo), `concurrency/SnakeRunner.java`

**El problema:** en el modelo original no había muerte: al chocar contra un obstáculo, la serpiente giraba al azar y seguía como si nada. Sin muertes no existe "la primera en morir" ni tampoco una carrera con sobrevivientes reales.

**Qué hicimos:** ahora chocar con un obstáculo es letal. El runner registra la muerte y sale de su bucle:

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

`RaceTracker` va asignando el orden de muerte con `AtomicInteger.incrementAndGet()`, guardado en un `ConcurrentHashMap<Snake,Integer>`. `longestAlive()` filtra las que siguen vivas y se queda con la de mayor `Snake::length`; `worstSnake()` toma la muerte con el ordinal más chico.

**Por qué funciona:** cada serpiente tiene un único hilo que la escribe (su propio runner): el flag `dead` es `volatile`, la longitud se lee bajo el candado privado del cuerpo (`bodyLock`), y el mapa de muertes es concurrente. Con eso, cualquier lectura individual queda garantizada como segura en todo momento; la coherencia del resumen global se resuelve aparte, con la barrera que explicamos en el punto 3.3, no metiendo más candados.

---

### 3.3. La suspensión no es instantánea: una barrera de quiescencia

**Archivos:** `concurrency/PauseControl.java`, `ui/legacy/SnakeApp.java`

**El problema:** si la UI leyera el estado justo después de llamar a `pause()`, algunos runners podían seguir dando pasos durante todo lo que les faltara de su `sleep`. El resumen mostraría un estado a medias: una serpiente que ya avanzó después de la "foto" y otra que todavía no llegó a detenerse. Sondear con algo como `while (!todosPausados) sleep(1)` habría sido, otra vez, espera activa.

**Qué hicimos:** `PauseControl` incorpora un quórum por cada ciclo de pausa: al pausar se crea un `CountDownLatch(activeParties)`; cada runner lo cuenta hacia abajo cuando llega a la barrera (dentro de `awaitIfPaused()`), y una serpiente que muere o termina hace `retire()`, que también descuenta del quórum si la pausa ya estaba activa. El coordinador espera con un timeout:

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
    SwingUtilities.invokeLater(gamePanel::repaint);  // pintar el estado ya estable
  });
}
```

**Por qué funciona:** cuando el latch llega a cero tenemos la garantía de quiescencia: ningún runner vivo puede seguir dentro de `step()`, todos están estacionados en la barrera o ya se retiraron, así que el estado del juego queda congelado y cualquier lectura agregada es coherente. Esperamos en un hilo virtual aparte para no bloquear jamás el EDT (la UI sigue respondiendo; si el usuario reanuda antes de llegar a la quiescencia, `awaitSuspension` simplemente retorna y el repintado pendiente muestra el estado vivo, sin drama). El timeout acota el peor caso por si algo raro pasara. Usamos `CountDownLatch` de un solo uso por ciclo, en vez de algo como `Phaser`, porque el quórum se vuelve a armar en cada pausa y los miembros solo se van retirando, nunca se vuelven a registrar.

---

### 3.4. Un resumen sin tearing en la barra de estado

**Archivo:** `ui/legacy/SnakeApp.java` (`GamePanel`)

**El problema:** si el resumen se arma leyendo los datos serpiente por serpiente, se pueden mezclar momentos distintos en el tiempo (tearing): por ejemplo, la longitud de la serpiente A ya después de la pausa, combinada con la de B todavía antes.

**Qué hicimos:** `GamePanel` recibe un `Supplier<String>` con el estado y lo pinta en la franja inferior que le reservamos (+40 px):

```text
Estado: PAUSED | Más larga viva: J1 (long. 12) | Peor: J2 (murió 1º)
```

**Por qué funciona:** ese texto se arma durante `paintComponent` (en el EDT), consultando `RaceTracker`. En PAUSED, esa lectura ocurre después de la barrera de quiescencia del punto 3.3, así que refleja una foto global consistente. Y como tanto el repintado tras la pausa como un eventual `resume()` quedan serializados en el EDT, es imposible mostrar un resumen mientras los hilos ya están corriendo de nuevo. Durante RUNNING el marcador se recalcula cada frame y puede quedar un poquito desfasado (lecturas débilmente consistentes), lo cual nos parece aceptable: el valor que de verdad importa es el que se captura al pausar.

---

## 4) Robustez bajo carga

Para esta parte hicimos configurables la velocidad y el número de serpientes por propiedades de sistema, armamos un arnés de estrés automatizado (`src/test/java/co/eci/snake/stress/LoadStressTest.java`) que ejercita los mismos caminos de concurrencia que la UI real pero sin Swing de por medio, y lo corrimos con 25 serpientes a una velocidad de más o menos 40 veces la normal. El arnés nos encontró un bug real de spawn que solo se manifiesta con N alto, y lo documentamos en el punto 4.3.

---

### 4.1. Población y velocidad configurables

**Archivos:** `ui/legacy/SnakeApp.java`, `concurrency/SnakeRunner.java`

`SnakeApp` ya leía `-Dsnakes=N`; ahora `SnakeRunner` también lee el ritmo base:

```java
this.baseSleepMs = Integer.getInteger("snake.baseSleepMs", 80);
this.turboSleepMs = Integer.getInteger("snake.turboSleepMs", 40);
```

Para correr bajo carga extrema:

```bash
mvn exec:java -Dsnakes=25 -Dsnake.baseSleepMs=2 -Dsnake.turboSleepMs=1
```

**Por qué funciona:** los valores por defecto no cambian (80/40 ms), pero estas propiedades nos dejan llevar el sistema al régimen donde las carreras realmente se manifiestan —cientos de pasos por segundo, 25 escritores concurrentes sobre el tablero— sin tener que tocar código para probarlo.

---

### 4.2. El arnés de estrés

**Archivo:** `src/test/java/co/eci/snake/stress/LoadStressTest.java`

Reproduce los cuatro actores concurrentes del juego real:

| Actor | Equivalente en el juego | Carga |
|-------|------------------------|-------|
| 25 `SnakeRunner` en hilos virtuales | hilos de serpientes | paso cada 2 ms (turbo 1 ms), unas 40 veces la velocidad normal |
| 2 "martillos de teclado" | listeners del EDT | ~220 000 giros concurrentes vía `turn()` (CAS sobre la dirección) |
| 1 "simulador de render" | `paintComponent` | más de 4 100 fotogramas: itera ratones, obstáculos, turbos y teleports, y hace `snapshot()` de las 25 serpientes mientras todo lo demás sigue mutando |
| Ciclos de pausa/reanudar | botón Pausar/Reanudar | 12 ciclos en 8 segundos, cada uno esperando la barrera de quiescencia del punto 3.3 antes de verificar nada |

Durante los ciclos de pausa corremos verificaciones estrictas (el estado tiene que estar realmente congelado); durante el render simulado, verificaciones más estructurales, en continuo.

---

### 4.3. Un bug que encontramos gracias a la prueba: spawn fuera del tablero con N alto

**El síntoma:** la primera corrida falló con `Posición fuera del tablero: Position[x=35, y=24]` (el tablero es de 35×28, así que las coordenadas válidas van de 0 a 34).

**La causa:** una precedencia de operadores mal puesta en la fórmula de spawn que venía del código original:

```java
int x = 2 + (i * 3) % board.width();   // se evalúa como 2 + ((i*3) % width)
```

Con `i = 11` da `2 + (33 % 35) = 35`, y la serpiente nace fuera del tablero. Con N ≤ 10 esto nunca pasa, porque los índices chicos no llegan a rozar el límite; en cuanto se sube a `-Dsnakes=20` o más, aparece de inmediato. Es exactamente el tipo de bug que busca esta parte 4: estaba ahí desde el principio, pero solo la carga lo saca a la luz.

**La corrección:** poner los paréntesis donde correspondía, tanto en `SnakeApp` como en el arnés:

```java
int x = (2 + (i * 3)) % board.width();
int y = (2 + (i * 2)) % board.height();
```

**Lo que nos deja esto:** ninguna cantidad de sincronización arregla un dato que nace inválido. Invariantes de dominio como "toda posición debe estar dentro del tablero" también hay que validarlas en los bordes de creación, no solo en los caminos concurrentes.

---

### 4.4. Invariantes que verificamos

**En quiescencia (pausa ya confirmada por el quórum, o sea con una lectura globalmente coherente):**

1. `length() == snapshot().size()` en todas las serpientes: el cuerpo y la longitud reportada tienen que coincidir.
2. Todas las posiciones de todos los cuerpos caen dentro de `[0,W)×[0,H)`.
3. Las serpientes muertas quedan congeladas de verdad: misma cabeza entre ciclos consecutivos, sin "zombis" que sigan avanzando.
4. Las serpientes vivas sí avanzaron entre ciclos: la suspensión no deja ningún hilo estancado sin que nos demos cuenta.
5. Los órdenes de muerte son únicos y positivos; `worstSnake()` coincide con el ordinal más chico; `longestAlive()` coincide con la más larga real y nunca es una que ya murió.
6. Los teleports son exactamente 2 pares, con mapeo involutivo (`tp.get(tp.get(a)) == a`).
7. Ratones, obstáculos y turbos siempre dentro de la capacidad física del tablero.

**En cada frame simulado (lecturas débilmente consistentes, igual que en el EDT real):**

8. Ninguna iteración sobre colecciones "vivas" lanza `ConcurrentModificationException`.
9. Los cuerpos nunca aparecen vacíos ni con posiciones fuera del tablero.
10. Los agregados de `RaceTracker` (`longestAlive`, `worstSnake`) nunca fallan ni devuelven una serpiente muerta como si fuera "la más larga viva".

**Contra deadlocks:** después de `shutdownNow()`, `awaitTermination(15 s)` confirma que las 25 serpientes terminan limpias (la interrupción atraviesa sin problema `Condition.await`, `CountDownLatch.await` y `Thread.sleep`). Corrimos el test tres veces seguidas y las tres pasaron.

---

### 4.5. ¿Los teleports y el turbo meten carreras nuevas?

Revisamos regla por regla bajo carga:

- **Teleports:** el mapa se arma una sola vez en el constructor y nunca vuelve a cambiar; los runners lo reciben mediante publicación segura (`submit()` establece el *happens-before* que necesitamos). Como no cambia, las lecturas quedan libres de carrera por construcción, y la involutividad que verificamos en cada ciclo confirma que ningún teleport quedó apuntando a un destino que no existe. El salto en sí ocurre dentro de `stepLock`, así que si dos serpientes llegan al mismo portal casi al mismo tiempo, quedan serializadas: las dos cruzan, pero en un orden bien definido.
- **Comerse ítems:** `mice.remove(next)` y `turbo.remove(next)` son atómicos respecto de las otras serpientes porque toda la transacción del paso queda bajo `stepLock` (ver 2.6). Dos serpientes no pueden comerse el mismo ratón o el mismo turbo, y el respawn que viene después también queda a salvo de terceros.
- **Turbo (el efecto temporal):** `turboTicks` vive en el propio runner, es estado de un solo escritor: solo su dueño lo lee y lo escribe. No hay nada compartido ahí, así que no hay carrera posible. Lo único que afecta es el ritmo de `sleep` de esa serpiente en particular.
- **Respawn cuando el tablero se llena:** `randomEmpty()`, ya determinista, devuelve `null` si no queda ninguna celda libre, y quien lo llama simplemente se salta el alta (ver 2.7). No vimos ninguna excepción ni ciclos de reintento, ni siquiera con 25 serpientes engordando y obstáculos multiplicándose (los vimos pasar de 4 a 18 durante el estrés).

---

### 4.6. Resultados

Tres corridas seguidas de `mvn test`, todas en verde (un extracto):

```text
STRESS OK: serpientes=25, ciclos pausa=12, frames simulados=4146,
           giros=225325, muertes=25, obstaculos=18, ratones=6
STRESS OK: serpientes=25, ciclos pausa=12, frames simulados=4114, ...
STRESS OK: serpientes=25, ciclos pausa=12, frames simulados=4095, ...
```

Sin `ConcurrentModificationException`, sin lecturas inconsistentes, sin deadlocks, sin serpientes zombis, y con las reglas de teleports y turbo intactas.
