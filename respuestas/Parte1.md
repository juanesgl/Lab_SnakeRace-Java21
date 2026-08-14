# Parte I — (Calentamiento) wait/notify en un programa multi-hilo


---

- Link del repositorio con el código modificado: 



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

--- 

## Diseño de sincronización (Control de pausa/ Reanudación)

1. ¿Qué lock (Monitor se utiliza)? 


2. ¿Cuál es la Condición (Predicate)?


3. ¿Cómo se evita el Busy-Waiting?


4. ¿Cómo se evitan los Lost Wakeups?