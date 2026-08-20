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

