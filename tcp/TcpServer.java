// =============================================================================
// TcpServer.java
// =============================================================================
// WHAT THIS FILE IS
//   This is the SERVER of the TCP chat application. It is the "post office" in
//   the middle: every client talks ONLY to the server, never directly to
//   another client.
//
// HOW DATA FLOWS THROUGH THE WHOLE SYSTEM
//   1. The server opens a ServerSocket on port 5000 and waits.
//   2. A TcpClient connects. The server accepts the connection and gets a
//      Socket, which is a private two-way pipe between the server and that one
//      client.
//   3. The server starts a NEW THREAD for that client, so that one slow or
//      broken client cannot freeze the others.
//   4. The client sends "JOIN:Alice". The server remembers Alice, shows her in
//      the client list, and tells EVERYBODY how many people are online.
//   5. The client sends "MSG:Alice:hello". The server copies that exact line to
//      every connected client (including Alice), so the message "appears on all
//      clients".
//   6. The client sends "LEAVE:Alice" (or its socket just dies). The server
//      removes Alice and tells everybody the new count.
//
// THE TEXT PROTOCOL (identical in the UDP version, on purpose)
//   JOIN:<name>          a client joins
//   MSG:<name>:<text>    a chat message
//   LEAVE:<name>         a client leaves
//   COUNT:<n>            server -> clients: how many people are online now
//
// Every line is plain text ended by a newline character.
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
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public class TcpServer {

    // The port we listen on. A port is like a door number on this computer:
    // the IP address finds the machine, the port finds the program on it.
    static final int PORT = 5000;

    // ---- GUI parts (Swing) --------------------------------------------------
    private JFrame frame;
    private DefaultListModel<String> clientListModel; // the DATA behind the list
    private JList<String> clientList;                 // the VISIBLE list widget
    private JTextArea logArea;

    // ---- Networking parts ---------------------------------------------------
    private ServerSocket serverSocket;

    // All clients that have successfully sent JOIN.
    // IMPORTANT: many threads touch this list at the same time (one thread per
    // client), so every read or write of it is wrapped in synchronized(clients).
    // Without that, two threads could change the list at the same moment and
    // corrupt it.
    private final List<ClientHandler> clients = new ArrayList<>();

    /**
     * Program entry point.
     * WHY: it builds the window and then starts the networking. Everything
     * Swing-related is started inside SwingUtilities.invokeLater so that the
     * window is created on the Swing thread (see buildGui for the full reason).
     */
    public static void main(String[] args) {
        SwingUtilities.invokeLater(() -> {
            TcpServer server = new TcpServer();
            server.buildGui();
            server.startServer();
        });
    }

    /**
     * Builds the server window: a list of connected clients on the left and a
     * log of everything that happens on the right.
     * WHY: the teacher's requirement "the server displays connected clients with
     * their IP addresses" is satisfied by clientList, and the log area lets us
     * show joins, leaves and messages during the demo.
     */
    private void buildGui() {
        frame = new JFrame("TCP Chat SERVER  -  port " + PORT);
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
     * Starts the part of the program that listens for clients.
     * WHY a separate thread: ServerSocket.accept() BLOCKS, meaning it stops and
     * waits until somebody connects. If we called it on the Swing thread the
     * whole window would freeze: no repainting, no clicking. So the waiting
     * happens on a background thread.
     */
    private void startServer() {
        // KEY CONCEPT: a background thread does the blocking network waiting,
        // so the GUI thread stays free to draw the window.
        Thread acceptThread = new Thread(this::acceptLoop, "accept-loop");
        acceptThread.setDaemon(true); // daemon = don't keep the JVM alive on exit
        acceptThread.start();
    }

    /**
     * The accept loop: waits forever for new clients and gives each one its own
     * thread.
     * WHY it exists: this is the heart of a TCP server. One ServerSocket can
     * accept any number of clients, one after another.
     */
    private void acceptLoop() {
        try {
            // KEY CONCEPT: ServerSocket "opens the door" on port 5000 and makes
            // this program reachable from the network.
            serverSocket = new ServerSocket(PORT);
            log("Server listening on TCP port " + PORT);
            log("Waiting for clients...");

            while (true) {
                // KEY CONCEPT: accept() blocks until a client connects, then
                // returns a brand-new Socket dedicated to THAT client. The
                // ServerSocket itself is never used to send chat data.
                Socket socket = serverSocket.accept();

                // Wrap the raw socket in our own small helper object.
                ClientHandler handler = new ClientHandler(socket);

                // KEY CONCEPT: one thread per client. Each client's thread sits
                // blocked on readLine() waiting for that client to type
                // something, which is why 3 clients can all chat at once.
                Thread clientThread = new Thread(handler, "client-" + handler.address);
                clientThread.setDaemon(true);
                clientThread.start();
            }
        } catch (IOException e) {
            // Happens if port 5000 is already in use, or when the socket closes.
            log("Server stopped: " + e.getMessage());
        }
    }

    /**
     * Decides what to do with one line of text received from one client.
     * WHY it exists: it is the single place where our text protocol is
     * understood. Keeping it in one method means the protocol is easy to read
     * and easy to compare with the UDP server, which has the same method.
     *
     * @param message the raw protocol line, e.g. "MSG:Alice:hello"
     * @param sender  the client that sent it
     */
    private void handleMessage(String message, ClientHandler sender) {
        if (message.startsWith("JOIN:")) {
            // Everything after "JOIN:" is the chosen username.
            sender.name = message.substring("JOIN:".length());

            synchronized (clients) {
                clients.add(sender); // the client is "connected" from now on
            }

            log(sender.name + " joined from " + sender.address);
            refreshClientList();

            // Tell everyone (including the newcomer) who arrived...
            broadcast("JOIN:" + sender.name);
            // ...and how many people are online, so each client can enable or
            // disable its Send button.
            broadcast("COUNT:" + countClients());

        } else if (message.startsWith("MSG:")) {
            // Split into at most 3 pieces: "MSG", name, text.
            // The limit of 3 matters: the chat text itself may contain ':'
            // characters and we must NOT cut it up.
            String[] parts = message.split(":", 3);
            if (parts.length == 3) {
                log(parts[1] + ": " + parts[2]);
                // KEY CONCEPT: broadcasting. The server forwards the message to
                // every connected client, which is how "a message from one
                // client appears on all clients".
                broadcast(message);
            }

        } else if (message.startsWith("LEAVE:")) {
            // A polite goodbye: the client told us it is going away.
            removeClient(sender);
        }
        // Anything else is ignored on purpose. A server should never crash
        // because somebody sent it nonsense.
    }

    /**
     * Sends one protocol line to every connected client.
     * WHY it exists: chat means "everybody sees it", so almost every event ends
     * with a broadcast.
     */
    private void broadcast(String message) {
        // Copy the list first, then send OUTSIDE the synchronized block.
        // WHY: sending can be slow. If we held the lock while sending, one slow
        // client could block every other thread that needs the list.
        List<ClientHandler> snapshot;
        synchronized (clients) {
            snapshot = new ArrayList<>(clients);
        }
        for (ClientHandler client : snapshot) {
            client.send(message);
        }
    }

    /**
     * Removes a client and tells the others.
     * WHY it exists: it is called from TWO different situations - a polite
     * LEAVE, and a sudden crash where the socket simply breaks. Both must end
     * with the same clean-up, so the code lives in one place.
     */
    private void removeClient(ClientHandler handler) {
        boolean wasConnected;
        synchronized (clients) {
            // remove() returns false if the client was not in the list, which
            // happens when this method runs twice for the same client (once for
            // LEAVE, once when its socket then closes). Harmless either way.
            wasConnected = clients.remove(handler);
        }

        handler.closeSocket();

        if (!wasConnected) {
            return; // already cleaned up, nothing left to announce
        }

        log(handler.name + " left (" + handler.address + ")");
        refreshClientList();
        broadcast("LEAVE:" + handler.name);
        broadcast("COUNT:" + countClients());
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
     * WHY it exists: the GUI must always match the real list of clients.
     */
    private void refreshClientList() {
        // Build the text rows first, while we safely hold the lock.
        List<String> rows = new ArrayList<>();
        synchronized (clients) {
            for (ClientHandler client : clients) {
                rows.add(client.name + "   (" + client.address + ")");
            }
        }

        // KEY CONCEPT: Swing components may only be touched by the Swing thread
        // (the "Event Dispatch Thread"). We are currently on a client thread,
        // so we hand the work over with invokeLater. Touching Swing from the
        // wrong thread causes rare, random, impossible-to-reproduce bugs.
        SwingUtilities.invokeLater(() -> {
            clientListModel.clear();
            for (String row : rows) {
                clientListModel.addElement(row);
            }
        });
    }

    /**
     * Writes one line into the server log area.
     * WHY it exists: it is called from many different threads, and it hides the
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
    // ClientHandler: everything the server knows about ONE connected client.
    // It is an inner class so it can call the server's log(), broadcast() and
    // removeClient() methods directly.
    // =========================================================================
    private class ClientHandler implements Runnable {

        private final Socket socket;   // the private pipe to this one client
        private final String address;  // "127.0.0.1:54321" - IP and port
        private String name = "?";     // filled in when JOIN arrives
        private PrintWriter out;       // for sending text TO this client
        private BufferedReader in;     // for reading text FROM this client

        ClientHandler(Socket socket) {
            this.socket = socket;
            // getInetAddress() = which machine connected.
            // getPort()        = which port on THAT machine the client used.
            // Together they uniquely identify this client, and this is exactly
            // what the assignment asks the server to display.
            this.address = socket.getInetAddress().getHostAddress() + ":" + socket.getPort();
        }

        /**
         * The body of this client's thread: read lines until the client goes
         * away.
         * WHY it exists: TCP gives us a stream of bytes; this loop turns that
         * stream into one protocol line at a time.
         */
        @Override
        public void run() {
            try {
                // A socket gives raw bytes. These two wrappers turn bytes into
                // text lines and back, always using UTF-8 so both sides agree.
                in = new BufferedReader(
                        new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                // 'true' = autoflush: println sends immediately instead of
                // waiting for the buffer to fill. Without it, messages would
                // seem to "stick" until later.
                out = new PrintWriter(
                        new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), true);

                String line;
                // KEY CONCEPT: readLine() blocks until a whole line arrives, and
                // returns null when the client closes the connection politely.
                while ((line = in.readLine()) != null) {
                    handleMessage(line, this);
                }
            } catch (IOException e) {
                // KEY CONCEPT: this catch is what makes the server survive a
                // client that crashes or is killed. The exception stops only
                // THIS thread; every other client keeps chatting.
                log("Connection error with " + name + " (" + address + "): " + e.getMessage());
            } finally {
                // Runs whether the client left politely, crashed, or errored.
                removeClient(this);
            }
        }

        /**
         * Sends one protocol line to this client.
         * WHY it exists: it hides the stream details and swallows the case
         * where the client disappeared a moment ago.
         */
        void send(String message) {
            if (out != null) {
                out.println(message); // println adds the newline the reader waits for
            }
        }

        /**
         * Closes this client's socket.
         * WHY it exists: an abandoned socket wastes a file handle on the
         * operating system, and closing it also wakes up the blocked readLine().
         */
        void closeSocket() {
            try {
                socket.close();
            } catch (IOException ignored) {
                // Already closed or broken - nothing useful left to do.
            }
        }
    }
}
