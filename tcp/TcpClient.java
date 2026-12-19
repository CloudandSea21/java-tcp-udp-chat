// =============================================================================
// TcpClient.java
// =============================================================================
// WHAT THIS FILE IS
//   This is the CLIENT of the TCP chat application. You run several copies of
//   it at the same time (3 or more for the demo). Each copy is one person in
//   the chat room.
//
// HOW DATA FLOWS THROUGH THIS FILE
//   1. The user types a name, an IP and a port and clicks Connect.
//   2. We create a Socket to the server. A Socket is a two-way pipe: we can
//      write text into it and read text out of it.
//   3. We immediately send "JOIN:<name>" so the server knows who we are.
//   4. A background thread sits on readLine() forever, waiting for anything the
//      server sends us (other people's messages, joins, leaves, counts).
//   5. When the user clicks Send we write "MSG:<name>:<text>" into the socket.
//      We do NOT print it ourselves - we wait for the server to send it back to
//      everybody. That way every client shows messages in the same order.
//   6. On Disconnect, or when the window is closed, we send "LEAVE:<name>" and
//      close the socket.
//
// THE TEXT PROTOCOL (identical in the UDP version, on purpose)
//   JOIN:<name>          we join
//   MSG:<name>:<text>    a chat message
//   LEAVE:<name>         we leave
//   COUNT:<n>            server -> us: how many people are online now
// =============================================================================

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

public class TcpClient {

    // Defaults that make the demo quick: everything on one machine.
    static final String DEFAULT_IP = "127.0.0.1"; // 127.0.0.1 = "this computer"
    static final int DEFAULT_PORT = 5000;

    // ---- GUI parts (Swing) --------------------------------------------------
    private JFrame frame;
    private JTextField nameField;
    private JTextField ipField;
    private JTextField portField;
    private JButton connectButton;
    private JButton disconnectButton;
    private JLabel onlineLabel;
    private JTextArea chatArea;
    private JTextField messageField;
    private JButton sendButton;

    // ---- Networking parts ---------------------------------------------------
    private Socket socket;
    private BufferedReader in;   // reads text FROM the server
    private PrintWriter out;     // writes text TO the server
    private String name = "";

    // ---- State we need in order to enable/disable buttons -------------------
    private volatile boolean connected = false; // volatile: read by 2 threads
    private int onlineCount = 0;

    /**
     * Program entry point.
     * WHY invokeLater: Swing windows must be created on the Swing thread, so we
     * ask Swing to run our set-up code there instead of on the main thread.
     */
    public static void main(String[] args) {
        SwingUtilities.invokeLater(() -> {
            TcpClient client = new TcpClient();
            client.buildGui();
        });
    }

    /**
     * Builds the client window: connection fields on top, chat in the middle,
     * the message box at the bottom.
     * WHY it exists: this is the entire user interface, kept in one method so
     * it is easy to read top-to-bottom and easy to compare with UdpClient.
     */
    private void buildGui() {
        frame = new JFrame("TCP Chat CLIENT");
        // DO_NOTHING_ON_CLOSE: we want to run our own code (send LEAVE) before
        // the window disappears, so we refuse the default behaviour and handle
        // the close ourselves in the WindowAdapter below.
        frame.setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
        frame.setLayout(new BorderLayout(8, 8));

        // --- top row: name / IP / port / Connect / Disconnect / Online ---
        nameField = new JTextField(8);
        ipField = new JTextField(DEFAULT_IP, 10);
        portField = new JTextField(String.valueOf(DEFAULT_PORT), 5);
        connectButton = new JButton("Connect");
        disconnectButton = new JButton("Disconnect");
        onlineLabel = new JLabel("Online: 0");

        JPanel topPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 6));
        topPanel.add(new JLabel("Name:"));
        topPanel.add(nameField);
        topPanel.add(new JLabel("Server IP:"));
        topPanel.add(ipField);
        topPanel.add(new JLabel("Port:"));
        topPanel.add(portField);
        topPanel.add(connectButton);
        topPanel.add(disconnectButton);
        topPanel.add(onlineLabel);

        // --- middle: the chat transcript ---
        chatArea = new JTextArea();
        chatArea.setEditable(false);   // you type in the box below, not in here
        chatArea.setLineWrap(true);    // long messages wrap instead of scrolling
        chatArea.setWrapStyleWord(true);
        JScrollPane chatScroll = new JScrollPane(chatArea);
        chatScroll.setPreferredSize(new Dimension(640, 340));
        chatScroll.setBorder(BorderFactory.createTitledBorder("Chat"));

        // --- bottom: message box + Send ---
        messageField = new JTextField(50);
        sendButton = new JButton("Send");

        JPanel bottomPanel = new JPanel(new BorderLayout(6, 6));
        bottomPanel.add(messageField, BorderLayout.CENTER);
        bottomPanel.add(sendButton, BorderLayout.EAST);

        frame.add(topPanel, BorderLayout.NORTH);
        frame.add(chatScroll, BorderLayout.CENTER);
        frame.add(bottomPanel, BorderLayout.SOUTH);

        // --- wire the buttons to the methods below ---
        connectButton.addActionListener(e -> connect());
        disconnectButton.addActionListener(e -> disconnect("You disconnected."));
        sendButton.addActionListener(e -> sendChatMessage());
        // Pressing Enter in the message box does the same as clicking Send.
        messageField.addActionListener(e -> sendChatMessage());

        // KEY CONCEPT: closing the window must disconnect cleanly, otherwise the
        // other clients would still see us in the list until the socket breaks.
        frame.addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                disconnect(null);  // sends LEAVE and closes the socket
                frame.dispose();   // now actually destroy the window
                System.exit(0);    // and stop the program
            }
        });

        setConnectedState(false); // start in the "not connected" state
        frame.pack();
        frame.setLocationByPlatform(true);
        frame.setVisible(true);
    }

    /**
     * Opens the connection to the server and announces us with JOIN.
     * WHY it exists: this is the "client connects to the server" requirement.
     */
    private void connect() {
        if (connected) {
            return; // already connected, ignore a second click
        }

        // --- read and check what the user typed ---
        name = nameField.getText().trim();
        if (name.isEmpty()) {
            JOptionPane.showMessageDialog(frame, "Please type a name first.");
            return;
        }
        // Our protocol uses ':' as the separator, so a name may not contain one.
        name = name.replace(":", "");

        String ip = ipField.getText().trim();
        int port;
        try {
            port = Integer.parseInt(portField.getText().trim());
        } catch (NumberFormatException ex) {
            JOptionPane.showMessageDialog(frame, "Port must be a number, e.g. " + DEFAULT_PORT);
            return;
        }

        try {
            // KEY CONCEPT: new Socket(ip, port) performs the TCP "three-way
            // handshake" and either succeeds with a real connection or throws.
            // This is the big difference from UDP: here a connection truly
            // exists, and we find out immediately if the server is not running.
            socket = new Socket(ip, port);

            // Turn the socket's raw bytes into readable/writable text lines.
            in = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            out = new PrintWriter(
                    new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), true);

            connected = true;
            setConnectedState(true);
            appendChat("*** Connected to " + ip + ":" + port + " as " + name);

            // Tell the server who we are. Until this arrives, the server does
            // not count us as a chat participant.
            out.println("JOIN:" + name);

            // KEY CONCEPT: a background thread listens for incoming messages.
            // readLine() blocks, so doing it on the Swing thread would freeze
            // the window completely.
            Thread receiveThread = new Thread(this::receiveLoop, "receive-loop");
            receiveThread.setDaemon(true);
            receiveThread.start();

        } catch (IOException ex) {
            // Typical cause: the server is not running, or a wrong IP/port.
            JOptionPane.showMessageDialog(frame,
                    "Could not connect to " + ip + ":" + port + "\n" + ex.getMessage());
        }
    }

    /**
     * Runs on the background thread: reads one line at a time from the server
     * until the connection ends.
     * WHY it exists: incoming messages can arrive at any moment, so something
     * has to be waiting for them all the time.
     */
    private void receiveLoop() {
        try {
            String line;
            // readLine() returns null when the server closes the connection.
            while ((line = in.readLine()) != null) {
                handleMessage(line);
            }
            // Server closed the connection politely.
            if (connected) {
                disconnect("*** Server closed the connection.");
            }
        } catch (IOException e) {
            // The connection broke (server killed, network down, socket closed
            // by our own disconnect()).
            if (connected) {
                disconnect("*** Connection lost: " + e.getMessage());
            }
        }
    }

    /**
     * Decides what one received protocol line means and updates the GUI.
     * WHY it exists: it is the mirror image of the server's handleMessage, and
     * the single place where our protocol is understood on the client side.
     */
    private void handleMessage(String message) {
        if (message.startsWith("MSG:")) {
            // Split into at most 3 pieces so that ':' inside the chat text
            // survives untouched.
            String[] parts = message.split(":", 3);
            if (parts.length == 3) {
                appendChat("[" + parts[1] + "] " + parts[2]);
            }

        } else if (message.startsWith("JOIN:")) {
            appendChat("*** " + message.substring("JOIN:".length()) + " joined the chat");

        } else if (message.startsWith("LEAVE:")) {
            appendChat("*** " + message.substring("LEAVE:".length()) + " left the chat");

        } else if (message.startsWith("COUNT:")) {
            // The server tells us how many people are online. We use it to
            // enable or disable the Send button.
            try {
                setOnlineCount(Integer.parseInt(message.substring("COUNT:".length())));
            } catch (NumberFormatException ignored) {
                // Malformed number - ignore rather than crash.
            }
        }
    }

    /**
     * Sends whatever is in the message box to the server.
     * WHY it exists: this is the "client sends messages to other clients"
     * requirement. Note that we send to the SERVER, which then forwards.
     */
    private void sendChatMessage() {
        // Requirement: "a client can only send messages if there are other
        // connected clients". onlineCount includes us, so we need at least 2.
        if (!connected || onlineCount < 2) {
            return;
        }

        String text = messageField.getText().trim();
        if (text.isEmpty()) {
            return; // don't send empty lines
        }

        // KEY CONCEPT: we write one protocol line into the socket. The server
        // will echo it to everybody, including us, so we deliberately do NOT
        // add it to our own chat area here.
        out.println("MSG:" + name + ":" + text);

        messageField.setText(""); // clear the box, ready for the next message
    }

    /**
     * Closes the connection, politely telling the server first.
     * WHY it exists: it is called from the Disconnect button, from the window's
     * close box, and from receiveLoop when the connection dies, so all three
     * paths end up in the same tidy state.
     *
     * @param reason a line to show in the chat area, or null to show nothing
     */
    private void disconnect(String reason) {
        if (!connected) {
            if (reason != null) {
                appendChat(reason);
            }
            return;
        }

        connected = false; // stop receiveLoop from reporting a second time

        try {
            // KEY CONCEPT: the polite goodbye. The server removes us straight
            // away and tells the other clients, instead of waiting for the
            // socket to break.
            out.println("LEAVE:" + name);
            socket.close(); // also wakes up the blocked readLine()
        } catch (IOException ignored) {
            // Already broken - the server will notice by itself.
        }

        setConnectedState(false);
        appendChat(reason != null ? reason : "*** You disconnected.");
    }

    /**
     * Remembers how many people are online and updates the label and the Send
     * button.
     * WHY it exists: the Send button must be greyed out when we are alone, and
     * this is the one place that decides it.
     */
    private void setOnlineCount(int count) {
        // Swing rule again: we are on the receive thread here, so hand the GUI
        // work to the Swing thread.
        SwingUtilities.invokeLater(() -> {
            onlineCount = count;
            onlineLabel.setText("Online: " + count);
            // Alone in the room -> nobody to talk to -> Send is disabled.
            sendButton.setEnabled(connected && count >= 2);
        });
    }

    /**
     * Switches the whole window between "connected" and "not connected" looks.
     * WHY it exists: it keeps all the button-enabling rules in one place, so
     * they can never disagree with each other.
     */
    private void setConnectedState(boolean isConnected) {
        // Called from the Swing thread (button clicks) and from the receive
        // thread (connection lost), so route it through invokeLater to be safe.
        SwingUtilities.invokeLater(() -> {
            connectButton.setEnabled(!isConnected);
            disconnectButton.setEnabled(isConnected);
            nameField.setEnabled(!isConnected);  // can't rename mid-chat
            ipField.setEnabled(!isConnected);
            portField.setEnabled(!isConnected);
            messageField.setEnabled(isConnected);
            if (!isConnected) {
                onlineCount = 0;
                onlineLabel.setText("Online: 0");
                sendButton.setEnabled(false);
            }
        });
    }

    /**
     * Adds one line to the chat area.
     * WHY it exists: it is called from both threads, and it hides the
     * invokeLater detail so the rest of the code stays readable.
     */
    private void appendChat(String text) {
        // KEY CONCEPT: Swing components may only be touched by the Swing thread
        // (the Event Dispatch Thread). Messages arrive on the receive thread, so
        // we schedule the update with invokeLater instead of doing it directly.
        // Updating Swing from another thread causes rare, random, hard-to-find
        // bugs such as a frozen or half-drawn window.
        SwingUtilities.invokeLater(() -> {
            chatArea.append(text + "\n");
            // Keep the newest line in view.
            chatArea.setCaretPosition(chatArea.getDocument().getLength());
        });
    }
}
