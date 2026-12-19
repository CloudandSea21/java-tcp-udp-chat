// =============================================================================
// UdpServer.java
// =============================================================================
// WHAT THIS FILE IS
//   This is the SERVER of the UDP chat application. Compare it side by side
//   with tcp/TcpServer.java: the window, the protocol and almost every method
//   name are identical ON PURPOSE. The ONLY real differences are the
//   networking lines, which is exactly what we have to explain.
//
// THE BIG IDEA: UDP HAS NO CONNECTIONS
//   TCP has real connections. accept() hands you a Socket, and when that socket
//   breaks you KNOW the client is gone.
//   UDP has nothing of the sort. There is one single DatagramSocket on port
//   6000 and every packet from every client arrives through it. A packet is
//   just a lump of bytes with a return address written on it. Nobody
//   "connects" and nobody "disconnects"; packets simply arrive or don't.
//
//   So this server FAKES a connection list:
//     - when a packet "JOIN:<name>" arrives, we write down the sender's IP
//       address and port and call that a "connected client";
//     - when "LEAVE:<name>" arrives, we cross it off;
//     - and because a crashed client can never send LEAVE, we also cross off
//       any client we have not heard from for 15 seconds. Clients send a small
//       "PING:<name>" every 5 seconds just to prove they are still alive.
//
// HOW DATA FLOWS THROUGH THE WHOLE SYSTEM
//   1. The server opens ONE DatagramSocket on port 6000.
//   2. A single background thread loops forever on socket.receive().
//   3. Each packet is turned into a String and handed to handleMessage along
//      with the sender's address and port.
//   4. Chat messages are re-sent, one packet per client, to everyone in the
//      fake connection list. That is how a message "appears on all clients".
//
// WHAT WE DELIBERATELY DO NOT FIX
//   UDP packets can be LOST, DUPLICATED or arrive OUT OF ORDER, and we do not
//   repair any of that. There are no acknowledgements, no retransmissions and
//   no sequence numbers anywhere in this file. That is not a bug: it is the
//   point of the TCP vs UDP comparison.
//
// THE TEXT PROTOCOL (identical to the TCP version, plus PING)
//   JOIN:<name>          a client joins
//   MSG:<name>:<text>    a chat message
//   LEAVE:<name>         a client leaves
//   COUNT:<n>            server -> clients: how many people are online now
//   PING:<name>          client -> server: "I am still here" (UDP only)
// =============================================================================

import javax.swing.DefaultListModel;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.SwingUtilities;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public class UdpServer {

    // The port we listen on. We use 6000 so the UDP app can run at the same
    // time as the TCP app (which uses 5000) during the demo.
    static final int PORT = 6000;

    // The biggest packet we are willing to receive, in bytes.
    // WHY a fixed size: unlike a TCP stream, a UDP packet has to be read into a
    // buffer you prepared in advance. Anything longer than this gets silently
    // CUT OFF, which is another UDP surprise that TCP does not have.
    static final int BUFFER_SIZE = 1024;

    // If we hear nothing from a client for this long, we assume it died.
    static final long TIMEOUT_MS = 15000;      // 15 seconds
    static final long CHECK_EVERY_MS = 5000;   // how often we look for dead clients

    // ---- GUI parts (Swing) --------------------------------------------------
    private JFrame frame;
    private DefaultListModel<String> clientListModel; // the DATA behind the list
    private JList<String> clientList;                 // the VISIBLE list widget
    private JTextArea logArea;

    // ---- Networking parts ---------------------------------------------------
    private DatagramSocket serverSocket;

    // Our FAKE connection list: everyone who sent JOIN and has not left or
    // timed out. Two threads touch it (the receive loop and the timeout
    // checker), so every read or write is wrapped in synchronized(clients).
    private final List<ClientInfo> clients = new ArrayList<>();

    /**
     * Program entry point.
     * WHY: it builds the window and then starts the networking, all inside
     * invokeLater so the window is created on the Swing thread.
     */
    public static void main(String[] args) {
        SwingUtilities.invokeLater(() -> {
            UdpServer server = new UdpServer();
            server.buildGui();
            server.startServer();
        });
    }

    /**
     * Builds the server window: a list of "connected" clients on the left and a
     * log of everything that happens on the right.
     * WHY: identical to the TCP server's window so the two apps can be compared
     * without the GUI getting in the way.
     */
    private void buildGui() {
        frame = new JFrame("UDP Chat SERVER  -  port " + PORT);
        frame.setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        frame.setLayout(new BorderLayout(8, 8));

        // --- left: the list of connected clients ---
        clientListModel = new DefaultListModel<>();
        clientList = new JList<>(clientListModel);
        JScrollPane clientScroll = new JScrollPane(clientList);
        clientScroll.setPreferredSize(new Dimension(260, 400));

        JPanel leftPanel = new JPanel(new BorderLayout(4, 4));
        leftPanel.add(new JLabel("Connected clients (name + IP:port)"), BorderLayout.NORTH);
        leftPanel.add(clientScroll, BorderLayout.CENTER);

        // --- right: the activity log ---
        logArea = new JTextArea();
        logArea.setEditable(false); // the log is for reading, not typing
        JScrollPane logScroll = new JScrollPane(logArea);
        logScroll.setPreferredSize(new Dimension(460, 400));

        JPanel rightPanel = new JPanel(new BorderLayout(4, 4));
        rightPanel.add(new JLabel("Server log"), BorderLayout.NORTH);
        rightPanel.add(logScroll, BorderLayout.CENTER);

        frame.add(leftPanel, BorderLayout.WEST);
        frame.add(rightPanel, BorderLayout.CENTER);
        frame.pack();
        frame.setLocationByPlatform(true);
        frame.setVisible(true);
    }

    /**
     * Starts the two background threads this server needs.
     * WHY a separate thread for each: socket.receive() BLOCKS until a packet
     * arrives, and the timeout checker has to sleep between checks. Doing
     * either on the Swing thread would freeze the window.
     */
    private void startServer() {
        // KEY CONCEPT: one thread receives packets...
        Thread receiveThread = new Thread(this::receiveLoop, "receive-loop");
        receiveThread.setDaemon(true); // daemon = don't keep the JVM alive on exit
        receiveThread.start();

        // ...and a second thread removes clients that went quiet. TCP needs no
        // such thread, because a broken TCP socket reports itself.
        Thread timeoutThread = new Thread(this::timeoutLoop, "timeout-checker");
        timeoutThread.setDaemon(true);
        timeoutThread.start();
    }

    /**
     * The receive loop: waits forever for packets from ANY client.
     * WHY it exists: this is the heart of a UDP server. Notice that there is no
     * accept(), no per-client socket and no per-client thread - every client in
     * the room is served by this one loop.
     */
    private void receiveLoop() {
        try {
            // KEY CONCEPT: ONE DatagramSocket handles every client. Compare with
            // TCP, where the ServerSocket produced a separate Socket per client.
            serverSocket = new DatagramSocket(PORT);
            log("Server listening on UDP port " + PORT);
            log("Waiting for clients...");

            while (true) {
                // The empty box a packet will be copied into.
                byte[] buffer = new byte[BUFFER_SIZE];
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);

                // KEY CONCEPT: receive() blocks until one packet arrives, then
                // fills in both the data AND the sender's address and port.
                // That return address is the only reason we can reply at all -
                // there is no connection to reply "through".
                serverSocket.receive(packet);

                // getLength() is how many bytes actually arrived; the rest of
                // the 1024-byte buffer is empty and must not be included.
                String message = new String(packet.getData(), 0, packet.getLength(),
                        StandardCharsets.UTF_8);

                handleMessage(message, packet.getAddress(), packet.getPort());
            }
        } catch (IOException e) {
            // Happens if port 6000 is already in use, or when the socket closes.
            log("Server stopped: " + e.getMessage());
        }
    }

    /**
     * Decides what to do with one packet received from one client.
     * WHY it exists: it is the single place where our text protocol is
     * understood, and it is deliberately almost identical to the TCP server's
     * version so the two can be compared line by line.
     *
     * @param message the raw protocol text, e.g. "MSG:Alice:hello"
     * @param address the IP address the packet came from
     * @param port    the port the packet came from
     */
    private void handleMessage(String message, InetAddress address, int port) {
        // KEY CONCEPT: address + port together identify a client. This pair is
        // the UDP stand-in for a TCP connection.
        ClientInfo client = findClient(address, port);

        // ANY packet proves the client is alive, so refresh its timer first.
        if (client != null) {
            client.lastSeenTime = System.currentTimeMillis();
        }

        if (message.startsWith("JOIN:")) {
            if (client == null) {
                // A new client: write down its return address. This is the line
                // that "fakes" a connection.
                String name = message.substring("JOIN:".length());
                ClientInfo newClient = new ClientInfo(name, address, port);

                synchronized (clients) {
                    clients.add(newClient);
                }

                log(name + " joined from " + newClient.address());
                refreshClientList();

                // Tell everyone (including the newcomer) who arrived...
                broadcast("JOIN:" + name);
                // ...and how many people are online, so each client can enable
                // or disable its Send button.
                broadcast("COUNT:" + countClients());
            }
            // A repeated JOIN from a client we already know is ignored. UDP can
            // duplicate packets, so this really can happen.

        } else if (message.startsWith("MSG:")) {
            // Only clients that joined may chat. A packet from a stranger is
            // dropped - a server must never crash because of stray traffic.
            if (client != null) {
                // Split into at most 3 pieces: "MSG", name, text.
                // The limit of 3 matters: the chat text itself may contain ':'
                // characters and we must NOT cut it up.
                String[] parts = message.split(":", 3);
                if (parts.length == 3) {
                    log(parts[1] + ": " + parts[2]);
                    // KEY CONCEPT: broadcasting. We send one separate packet to
                    // each client. UDP has no "send to everyone" for us here, so
                    // the loop inside broadcast() does it by hand.
                    broadcast(message);
                }
            }

        } else if (message.startsWith("LEAVE:")) {
            if (client != null) {
                removeClient(client, "left");
            }

        } else if (message.startsWith("PING:")) {
            // Nothing more to do: lastSeenTime was already refreshed above.
            // KEY CONCEPT: this heartbeat is what replaces TCP's ability to
            // notice a dead connection by itself.
        }
        // Anything else is ignored on purpose.
    }

    /**
     * Finds the client that owns this address+port pair, or null.
     * WHY it exists: UDP gives us no client object, only a return address, so
     * every incoming packet has to be matched against our list by hand.
     */
    private ClientInfo findClient(InetAddress address, int port) {
        synchronized (clients) {
            for (ClientInfo client : clients) {
                // equals() compares the actual IP address, not the object.
                if (client.ipAddress.equals(address) && client.port == port) {
                    return client;
                }
            }
        }
        return null;
    }

    /**
     * Sends one protocol line to every connected client.
     * WHY it exists: chat means "everybody sees it", so almost every event ends
     * with a broadcast.
     */
    private void broadcast(String message) {
        // Copy the list first, then send OUTSIDE the synchronized block, so a
        // slow send cannot block the other thread that needs the list.
        List<ClientInfo> snapshot;
        synchronized (clients) {
            snapshot = new ArrayList<>(clients);
        }
        for (ClientInfo client : snapshot) {
            send(client, message);
        }
    }

    /**
     * Sends one protocol line to ONE client as a single UDP packet.
     * WHY it exists: it hides the "turn text into bytes, wrap in a packet,
     * address it, fire it off" ritual that UDP needs for every single message.
     */
    private void send(ClientInfo client, String message) {
        try {
            // KEY CONCEPT: UDP sends BYTES, not text, so we convert first.
            byte[] data = message.getBytes(StandardCharsets.UTF_8);

            // KEY CONCEPT: every packet carries its own destination address and
            // port. In TCP you write into an already-connected stream and the
            // destination is implied; in UDP you re-address every message.
            DatagramPacket packet = new DatagramPacket(data, data.length,
                    client.ipAddress, client.port);

            // KEY CONCEPT: send() returns as soon as the packet has been handed
            // to the operating system. It does NOT wait for the client to get
            // it, and it does NOT tell us if the packet is lost on the way.
            // There is no acknowledgement anywhere in UDP.
            serverSocket.send(packet);
        } catch (IOException e) {
            // An error here means the packet could not even leave this machine.
            log("Could not send to " + client.name + ": " + e.getMessage());
        }
    }

    /**
     * Removes a client and tells the others.
     * WHY it exists: it is called from TWO different situations - a polite
     * LEAVE, and a timeout where the client vanished without saying anything.
     * Both must end with the same clean-up, so the code lives in one place.
     *
     * @param reason the word to show in the log: "left" or "timed out"
     */
    private void removeClient(ClientInfo client, String reason) {
        boolean wasConnected;
        synchronized (clients) {
            wasConnected = clients.remove(client);
        }

        if (!wasConnected) {
            return; // already cleaned up, nothing left to announce
        }

        log(client.name + " " + reason + " (" + client.address() + ")");
        refreshClientList();
        broadcast("LEAVE:" + client.name);
        broadcast("COUNT:" + countClients());
    }

    /**
     * Runs on its own thread: every few seconds, removes clients we have not
     * heard from recently.
     * WHY it exists: a UDP client that crashes, is killed, or loses its network
     * can never send LEAVE. Without this loop it would sit in the client list
     * forever, because UDP gives the server no other way to notice.
     */
    private void timeoutLoop() {
        while (true) {
            try {
                Thread.sleep(CHECK_EVERY_MS);
            } catch (InterruptedException e) {
                return; // the program is shutting down
            }

            long now = System.currentTimeMillis();

            // Collect the dead ones first, then remove them afterwards.
            // WHY: removeClient() changes the list, and changing a list while
            // looping over it throws ConcurrentModificationException.
            List<ClientInfo> deadClients = new ArrayList<>();
            synchronized (clients) {
                for (ClientInfo client : clients) {
                    // KEY CONCEPT: "silence for 15 seconds" is our only
                    // available definition of a dead UDP client.
                    if (now - client.lastSeenTime > TIMEOUT_MS) {
                        deadClients.add(client);
                    }
                }
            }

            for (ClientInfo client : deadClients) {
                removeClient(client, "timed out");
            }
        }
    }

    /**
     * How many clients are currently connected.
     * WHY it exists: the COUNT message needs this number, and the clients use
     * it to decide whether Send should be clickable.
     */
    private int countClients() {
        synchronized (clients) {
            return clients.size();
        }
    }

    /**
     * Rewrites the "connected clients" list in the window.
     * WHY it exists: the GUI must always match our fake connection list.
     */
    private void refreshClientList() {
        // Build the text rows first, while we safely hold the lock.
        List<String> rows = new ArrayList<>();
        synchronized (clients) {
            for (ClientInfo client : clients) {
                rows.add(client.name + "   (" + client.address() + ")");
            }
        }

        // KEY CONCEPT: Swing components may only be touched by the Swing thread
        // (the "Event Dispatch Thread"). We are on the receive or timeout
        // thread here, so we hand the work over with invokeLater. Touching
        // Swing from the wrong thread causes rare, random,
        // impossible-to-reproduce bugs.
        SwingUtilities.invokeLater(() -> {
            clientListModel.clear();
            for (String row : rows) {
                clientListModel.addElement(row);
            }
        });
    }

    /**
     * Writes one line into the server log area.
     * WHY it exists: it is called from several threads, and it hides the
     * invokeLater detail so the rest of the code stays readable.
     */
    private void log(String text) {
        // Same reason as refreshClientList: only the Swing thread may change
        // logArea, so we schedule the change instead of doing it directly.
        SwingUtilities.invokeLater(() -> {
            logArea.append(text + "\n");
            // Scroll to the bottom so the newest line is visible.
            logArea.setCaretPosition(logArea.getDocument().getLength());
        });
    }

    // =========================================================================
    // ClientInfo: everything the server remembers about ONE "connected" client.
    //
    // Compare this with TcpServer.ClientHandler. The TCP version owns a Socket
    // and a Thread - a real, living connection. This version owns nothing but
    // an address, a port and a timestamp: a note on a piece of paper saying
    // "somebody at this address said hello recently".
    // =========================================================================
    private static class ClientInfo {
        private final String name;
        private final InetAddress ipAddress; // which machine
        private final int port;              // which port on that machine
        private volatile long lastSeenTime;  // when we last heard anything

        ClientInfo(String name, InetAddress ipAddress, int port) {
            this.name = name;
            this.ipAddress = ipAddress;
            this.port = port;
            this.lastSeenTime = System.currentTimeMillis();
        }

        /**
         * The client's address as "IP:port", for the GUI list and the log.
         * WHY it exists: the assignment asks the server to display connected
         * clients with their IP addresses and ports.
         */
        String address() {
            return ipAddress.getHostAddress() + ":" + port;
        }
    }
}
