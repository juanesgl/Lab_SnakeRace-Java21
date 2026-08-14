# Parte I — (Calentamiento) wait/notify en un programa multi-hilo

Link del repositorio con el código modificado: 


[Repo modificado](https://github.com/juanesgl/wait-notify-excercise)


---

Para esta parte lo que realizamos fue una pequeña modificacíón de las clases ```Control``` y ```PrimeFinderThread``` 

#### Modificación para ```Control``` 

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


    /*Código nuevo */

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

#### Modificación para ```PrimeFinderThread```

```java

    /* 
    Códgo exacto 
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

## Diseño de sincronización (Control de pausa/reanudación)

### 1. ¿Qué lock (Monitor) se utiliza?

El monitor de sincronización utilizado es la **instancia compartida del objeto `Control`**, usando `this` como cerrojo dentro de los bloques o métodos `synchronized`.

Como este objeto es compartido entre el hilo principal de control y los hilos de búsqueda (`PrimeFinderThread`), tanto la modificación del estado como la comprobación de la pausa se realizan de forma sincronizada. De esta manera, se evita que dos hilos accedan o modifiquen el estado al mismo tiempo.

### 2. ¿Cuál es la condición (Predicate)?

La condición que se evalúa es el **estado de pausa del sistema**, representado, por ejemplo, mediante un indicador booleano como `isPaused()`.

- Mientras el sistema se encuentre pausado, los hilos de búsqueda deben detener temporalmente su ejecución.
- La condición se comprueba dentro de un ciclo `while`, ya que un hilo puede despertarse de un `wait()` sin que realmente haya cambiado la condición (**spurious wakeup**).
- Por esto, al despertarse, el hilo vuelve a comprobar si realmente puede continuar.

### 3. ¿Cómo se evita el Busy-Waiting?

Se evita el **busy-waiting** al no utilizar ciclos de espera activa como `while (paused);`, ya que estos harían que el hilo consumiera CPU constantemente sin realizar trabajo útil.

En cambio, cuando el sistema está pausado, el hilo utiliza `wait()` sobre el monitor. Esto hace que el hilo quede suspendido mientras espera y, además, **libera el monitor**, permitiendo que otros hilos puedan acceder al objeto `Control` y realizar las operaciones necesarias.

Cuando el sistema cambia nuevamente a un estado de ejecución, el hilo puede ser notificado y continuar su trabajo.

### 4. ¿Cómo se evitan los Lost Wakeups?

Los **lost wakeups** se evitan principalmente asegurando que la comprobación de la condición, el cambio de estado y la notificación se realicen utilizando el **mismo monitor**.

Esto se consigue mediante:

- **Protección mediante el monitor:** tanto la lectura del estado de pausa por parte de los hilos secundarios como la modificación de dicho estado por parte del hilo principal se realizan dentro de bloques `synchronized` sobre el mismo objeto. Así, la comprobación de la condición y la notificación se realizan de forma segura.

- **Uso de `while`:** después de salir de `wait()`, el hilo vuelve a comprobar la condición. Esto permite manejar tanto despertares espurios como situaciones en las que el hilo es notificado, pero todavía no puede continuar.

- **Uso de `notifyAll()`:** al cambiar el estado de pausa, se utiliza `notifyAll()` en lugar de `notify()`. De esta forma, todos los hilos que estén esperando en el monitor tienen la oportunidad de despertarse y comprobar nuevamente la condición.

En conjunto, el uso del **mismo monitor + `wait()` + `while` + `notifyAll()`** permite controlar la pausa y reanudación sin recurrir a espera activa y reduciendo el riesgo de perder notificaciones.

--- 

## Prueba de que funciona 

![Foto de que si funciona](../img/part1.png)