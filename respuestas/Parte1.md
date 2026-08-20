# Parte I — (Calentamiento) wait/notify en un programa multi-hilo

Link del repositorio con el código modificado:

[Repo modificado](https://github.com/juanesgl/wait-notify-excercise)

---

Para esta parte no tocamos casi nada de la lógica original: lo que hicimos fue modificar las clases `Control` y `PrimeFinderThread` para meter la pausa periódica que pide el enunciado.

#### Modificación en `Control`

```java

    /* Otro código 
    .
    .
    .
    */

    @Override
    public void run() {
        for(int i = 0; i < NTHREADS; i++ ) {
            pft[i].start();
        }


    /* Código nuevo */

        Scanner scanner = new Scanner(System.in);

        for (;;) {
            try {
                Thread.sleep(TMILISECONDS);
            } catch (InterruptedException e) {
                e.printStackTrace();
            }

            boolean anyAlive = false;
            for (PrimeFinderThread elem : pft) {
                if (elem.isAlive()) {
                    anyAlive = true;
                    break;
                }
            }

            if (!anyAlive) {
                System.out.println("Todos los threads terminados");
                break;
            }

            synchronized (this) {
                paused = true;
            }

            try { Thread.sleep(50); } catch (InterruptedException e) {}

            int totalPrimes = 0;
            for (PrimeFinderThread t : pft) {
                totalPrimes += t.getPrimes().size();
            }

            System.out.println("\n--- HILOS PAUSADOS ---");
            System.out.println("Primos encontrados hasta el momento: " + totalPrimes);
            System.out.println("Presione ENTER para reanudar...");

            scanner.nextLine();

            synchronized (this) {
                paused = false;
                this.notifyAll();
            }

        }
        scanner.close();
    }

    public synchronized void checkPause() {
        while (paused) {
            try {
                this.wait();
            } catch (InterruptedException e) {
                e.printStackTrace();
            }
        }
    }
}

```

#### Modificación en `PrimeFinderThread`

```java

    /* 
    Código exacto 
    . 
    .
    .
    */
	
	public PrimeFinderThread(int a, int b, Control control) {
		super();
        this.primes = new LinkedList<>(); // Se añade esto 
		this.a = a;
		this.b = b;
        this.control = control;
	}

        @Override
	public void run(){
            for (int i= a;i < b;i++){
                control.checkPause();
                if (isPrime(i)){
                    primes.add(i);
                    System.out.println(i);
                }
            }
	}
	
    /*
    Código exacto
    .
    .
    .

    */

```

## Diseño de sincronización (control de pausa/reanudación)

### 1. ¿Qué lock (monitor) usamos?

Usamos la propia instancia de `Control` como monitor, es decir `this` dentro de los bloques `synchronized`. Como ese objeto es el que comparten el hilo principal (el que decide cuándo pausar) y todos los `PrimeFinderThread`, con un solo candado nos alcanza para que la lectura y la escritura del estado de pausa nunca se crucen.

### 2. ¿Cuál es la condición?

La condición es simplemente si el sistema está pausado o no (`paused`). Cada hilo trabajador la revisa dentro de un `while` y no de un `if`, porque un `wait()` se puede despertar sin que la condición realmente haya cambiado (el clásico *spurious wakeup*). Si eso llega a pasar, el hilo simplemente vuelve a dormirse en vez de seguir de largo.

### 3. ¿Cómo evitamos el busy-waiting?

La idea era no dejar ningún hilo dando vueltas en algo como `while (paused);`, gastando CPU sin hacer nada útil. Por eso, cuando el sistema está pausado, el hilo trabajador llama a `wait()` sobre el monitor: eso lo suspende de verdad (no consume ciclos de CPU) y además libera el candado, para que el hilo principal pueda entrar a leer y modificar `paused` sin quedar bloqueado esperándolo. Cuando llega el momento de reanudar, el hilo se despierta solo, gracias a la notificación.

### 4. ¿Cómo evitamos perder notificaciones (lost wakeups)?

Este fue el punto que más cuidado nos dio, y lo resolvimos combinando tres cosas:

- Todo lo que toca `paused` —leerlo o cambiarlo— pasa por el mismo monitor (`synchronized (this)` o métodos `synchronized`), así que no hay forma de que un hilo cambie el estado justo en el instante en que otro lo está revisando.
- Comprobamos la condición dentro de un `while`, no de un `if`: si un hilo se despierta antes de tiempo, o incluso de más, vuelve a comprobar y sigue esperando si todavía no le toca continuar.
- Usamos `notifyAll()` en lugar de `notify()`. Con varios hilos trabajadores esperando sobre el mismo monitor, `notify()` solo despertaría a uno al azar y los demás podrían quedarse dormidos para siempre; con `notifyAll()` todos se despiertan, cada uno revisa la condición por su cuenta y sigue su camino (o vuelve a esperar si aún no corresponde).

En resumen: mismo monitor + `wait()` dentro de un `while` + `notifyAll()` fue lo que nos permitió pausar y reanudar el programa sin espera activa y sin arriesgarnos a que algún hilo se quedara esperando una notificación que ya había pasado.

---

## Prueba de que funciona

![Foto de que si funciona](../img/part1.png)
