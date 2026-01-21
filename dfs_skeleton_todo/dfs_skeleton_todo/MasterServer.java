import java.rmi.Naming;
import java.rmi.RemoteException;
import java.rmi.server.UnicastRemoteObject;
import java.util.*;

/**
 * Implementarea MasterServer.
 *
 * Observatii:
 *   - Master tine evidenta replicilor si un catalog de fisiere (hash -> lista de replici).
 *   - Cand o replica nu poate fi contactata, Master afiseaza un mesaj si continua.
 *   - Catalogul este actualizat la write(...) si folosit la read(...).
 */
public class MasterServer extends UnicastRemoteObject implements MasterServerInterface {

    private static final int REPLICATION_FACTOR = 2;

    /**
     * replicaId (ex: "1") -> localizare replica
     */
    private final Map<String, ReplicaLoc> replicaLocations = new HashMap<>();

    /**
     * Catalog de fisiere:
     *   - cheia este hash-ul (numele "fisierului"),
     *   - valoarea este lista de replici pe care hash-ul a fost scris.
     */
    private final Map<String, List<ReplicaLoc>> fileCatalog = new HashMap<>();

    protected MasterServer() throws RemoteException {
        super();
    }

    @Override
    public synchronized void registerReplicaServer(String replicaId, ReplicaLoc location) throws RemoteException {
        replicaLocations.put(replicaId, location);
        System.out.println("Master: registered replica " + replicaId + " at " + location.getHost());
    }

    @Override
    public synchronized List<ReplicaLoc> listReplicas() throws RemoteException {
        return new ArrayList<>(replicaLocations.values());
    }

    /**
     * Determina o ordine de replici pentru un anumit hash si alege primele 2 (daca exista).
     * In felul acesta, aceeasi valoare de hash va fi mapata intotdeauna pe aceleasi replici.
     */
    private synchronized List<ReplicaLoc> chooseReplicasForHash(String hash) {
        List<ReplicaLoc> all = new ArrayList<>(replicaLocations.values());
        all.sort(Comparator.comparing(ReplicaLoc::getId)); // id-urile "1","2","3", ...

        if (all.isEmpty()) {
            return all;
        }

        int n = all.size();
        int base = Math.abs(hash.hashCode());
        int firstIndex = base % n;
        int secondIndex = (firstIndex + 1) % n;

        List<ReplicaLoc> result = new ArrayList<>();
        result.add(all.get(firstIndex));
        if (secondIndex != firstIndex && n > 1) {
            result.add(all.get(secondIndex));
        }
        return result;
    }

    /**
     * Returneaza toate replicile in ordinea deterministica pornind de la hash.
     * Este folosita pentru a alege urmatoarea replica disponibila cand apar erori.
     */
    private synchronized List<ReplicaLoc> getReplicaRingOrder(String hash) {
        List<ReplicaLoc> all = new ArrayList<>(replicaLocations.values());
        all.sort(Comparator.comparing(ReplicaLoc::getId));

        if (all.isEmpty()) {
            return all;
        }

        int n = all.size();
        int base = Math.abs(hash.hashCode());
        int startIndex = base % n;

        List<ReplicaLoc> ordered = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            ordered.add(all.get((startIndex + i) % n));
        }
        return ordered;
    }

    @Override
    public synchronized void write(String hash, String message) throws RemoteException {
        List<ReplicaLoc> orderedCandidates = getReplicaRingOrder(hash);
        if (orderedCandidates.isEmpty()) {
            throw new RemoteException("No replicas registered.");
        }

        System.out.println("Master: WRITE hash=" + hash + " -> message=\"" + message + "\"");
        System.out.println("Master: candidate order = " + orderedCandidates);

        int desiredCopies = Math.min(REPLICATION_FACTOR, orderedCandidates.size());
        List<ReplicaLoc> storedOn = new ArrayList<>();

        for (ReplicaLoc loc : orderedCandidates) {
            if (storedOn.size() >= desiredCopies) {
                break;
            }
            try {
                String replicaName = "ReplicaServer" + loc.getId();
                ReplicaServerInterface replica =
                        (ReplicaServerInterface) Naming.lookup("//" + loc.getHost() + "/" + replicaName);

                replica.write(hash, message);

                storedOn.add(loc);

            } catch (Exception e) {
                System.out.println("Master: EROARE la WRITE pe replica " + loc.getId()
                        + " (host=" + loc.getHost() + "): " + e.getMessage());
            }
        }

        if (storedOn.isEmpty()) {
            throw new RemoteException("Write failed. No replicas available.");
        }

        fileCatalog.put(hash, new ArrayList<>(storedOn));

        if (storedOn.size() < desiredCopies) {
            System.out.println("Master: atentie, s-a scris doar pe " + storedOn.size()
                    + " replica(e) din " + desiredCopies);
        }
    }

    @Override
    public synchronized String read(String hash) throws RemoteException {
        System.out.println("Master: READ hash=" + hash);

        // Folosim catalogul de fisiere; daca lipseste, folosim mapping determinist.
        List<ReplicaLoc> candidates;

        if (fileCatalog.containsKey(hash) && !fileCatalog.get(hash).isEmpty()) {
            candidates = new ArrayList<>(fileCatalog.get(hash));
            System.out.println("Master: folosesc catalogul de fisiere pentru hash=" + hash);
        } else {
            candidates = chooseReplicasForHash(hash);
            System.out.println("Master: NU exista intrare in catalog pentru hash=" + hash
                    + ", folosesc chooseReplicasForHash(...)");
        }

        for (ReplicaLoc loc : candidates) {
            try {
                String replicaName = "ReplicaServer" + loc.getId();
                ReplicaServerInterface replica =
                        (ReplicaServerInterface) Naming.lookup("//" + loc.getHost() + "/" + replicaName);

                String result = replica.read(hash);
                if (result != null && !"File not found".equals(result)) {
                    System.out.println("Master: citit cu succes de pe replica " + loc.getId());
                    return result;
                } else {
                    System.out.println("Master: replica " + loc.getId() + " nu are hash-ul " + hash);
                }

            } catch (Exception e) {
                System.out.println("Master: EROARE la READ pe replica " + loc.getId()
                        + " (host=" + loc.getHost() + "): " + e.getMessage());
            }
        }

        return "File not found";
    }

    /**
     * Metoda main simpla pentru a porni MasterServer-ul.
     * Se porneste un registry pe portul 1099 daca nu exista si se face rebind pe numele "MasterServer".
     */
    public static void main(String[] args) {
        try {
            try {
                java.rmi.registry.LocateRegistry.createRegistry(1099);
                System.out.println("RMI registry started on port 1099.");
            } catch (RemoteException e) {
                System.out.println("RMI registry already running.");
            }

            MasterServer master = new MasterServer();
            Naming.rebind("MasterServer", master);
            System.out.println("MasterServer is running...");
        } catch (Exception e) {
            e.printStackTrace();
        }
    }
}
