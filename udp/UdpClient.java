// =============================================================================
// UdpClient.java
// =============================================================================
// WHAT THIS FILE IS
//   This is the CLIENT of the UDP chat application. You run several copies of
//   it at the same time (3 or more for the demo). Each copy is one person in
//   the chat room.
//
//   Compare it side by side with tcp/TcpClient.java: the window, the protocol
//   and almost every method name are identical ON PURPOSE. The ONLY real
//   differences are the networking lines.
//
// THE BIG IDEA: THERE IS NO CONNECTION TO MAKE
//   In the TCP client, "Connect" really connected: new Socket(ip, port) does a
//   handshake with the server and fails loudly if the server is not running.
//   Here, "Connect" does almost nothing. We open a local DatagramSocket (which
//   does not contact anybody) and fire a "JOIN:<name>" packet at the server.
//   If the server is switched off, that packet simply disappears into nothing
//   and we get NO error at all. We only discover the server is there when a
//   COUNT packet comes back.
//
// HOW DATA FLOWS THROUGH THIS FILE
//   1. The user types a name, an IP and a port and clicks Connect.
//   2. We create a DatagramSocket (our own local mailbox) and remember the
//      server's address and port.
//   3. We send "JOIN:<name>" as one packet.
//   4. A background thread loops on socket.receive(), waiting for packets from
//      the server (other people's messages, joins, leaves, counts).
//   5. A SECOND background thread sends "PING:<name>" every 5 seconds so the
//      server knows we are still alive. TCP needs no such thread.
//   6. Clicking Send fires one "MSG:<name>:<text>" packet. We do not print it
//      ourselves - we wait for the server to send it back to everybody.
//   7. On Disconnect, or when the window is closed, we send "LEAVE:<name>" and
//      close our socket.
//
// WHAT WE DELIBERATELY DO NOT FIX
//   Any of these packets can be LOST, DUPLICATED or arrive OUT OF ORDER, and we
//   do not repair any of it. A lost MSG packet means that message is gone
//   forever, with nobody informed. A lost JOIN means the server never knows we
//   arrived. There are no acknowledgements, retransmissions or sequence numbers
//   anywhere in this file - that is the point of the comparison with TCP.
//
// THE TEXT PROTOCOL (identical to the TCP version, plus PING)
//   JOIN:<name>          we join
//   MSG:<name>:<text>    a chat message
//   LEAVE:<name>         we leave
//   COUNT:<n>            server -> us: how many people are online now
//   PING:<name>          us -> server: "I am still here" (UDP only)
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
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;

public class UdpClient {

    // Defaults that make the demo quick: everything on one machine.
    static final String DEFAULT_IP = "127.0.0.1"; // 127.0.0.1 = "this computer"
    static final int DEFAULT_PORT = 6000;

    // The biggest packet we are willing to receive, in bytes. Must be at least
    // as big as the server's buffer, or long messages would arrive cut off.
    static final int BUFFER_SIZE = 1024;

    // How often we tell the server we are still alive. The server gives up on
    // us after 15 seconds of silence, so 5 seconds leaves room for two lost
    // PINGs in a row - which, this being UDP, can genuinely happen.
    static final long PING_EVERY_MS = 5000;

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
    private DatagramSocket socket;        // our own local mailbox
    private InetAddress serverAddress;    // where we send everything
    private int serverPort;
    private String name = "";

    // ---- State we need in order to enable/disable buttons -------------------
    private volatile boolean connected = false; // volatile: read by 3 threads
    private int onlineCount = 0;

    /**
     * Program entry point.
     * WHY invokeLater: Swing windows must be created on the Swing thread, so we
     * ask Swing to run our set-up code there instead of on the main thread.
     */
    public static void main(String[] args) {
        SwingUtilities.invokeLater(() -> {
            UdpClient client = new UdpClient();
            client.buildGui();
        });
    }

    /**
     * Builds the client window: connection fields on top, chat in the middle,
     * the message box at the bottom.
     * WHY it exists: this is the entire user interface, kept in one method so
     * it is easy to read top-to-bottom and easy to compare with TcpClient.
     */
    private void buildGui() {
        frame = new JFrame("UDP Chat CLIENT");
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

        // KEY CONCEPT: closing the window must disconnect cleanly. In UDP this
        // matters even more than in TCP: if we vanish without sending LEAVE, the
        // server has to wait a full 15 seconds for the timeout before the other
        // clients stop seeing us.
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
     * Opens our local socket and announces us with JOIN.
     * WHY it exists: it is the UDP twin of the TCP client's connect(), and the
     * single best place to see what "connectionless" really means.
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
            // KEY CONCEPT: this looks up the server's IP address but does NOT
            // contact it. Nothing is connected yet.
            serverAddress = InetAddress.getByName(ip);
            serverPort = port;

            // KEY CONCEPT: an empty constructor means "give me any free local
            // port". This opens a mailbox on OUR machine and touches the
            // network not at all. Compare with TCP, where new Socket(ip, port)
            // performs a real handshake and throws if the server is absent.
            socket = new DatagramSocket();

            connected = true;
            setConnectedState(true);
            appendChat("*** Using server " + ip + ":" + port + " as " + name);
            // Honest wording, because at this moment we genuinely do not know
            // whether anybody is listening at that address.
            appendChat("*** (UDP has no connection: if the server is off, "
                    + "nothing will happen and no error will appear)");

            // KEY CONCEPT: a background thread listens for incoming packets.
            // We start it BEFORE sending JOIN so that the server's reply cannot
            // arrive before we are ready to read it.
            Thread receiveThread = new Thread(this::receiveLoop, "receive-loop");
            receiveThread.setDaemon(true);
            receiveThread.start();

            // KEY CONCEPT: the heartbeat thread. Without it the server would
            // drop us after 15 seconds of silence, because UDP gives it no
            // other way to tell a quiet client from a dead one.
            Thread pingThread = new Thread(this::pingLoop, "ping-loop");
            pingThread.setDaemon(true);
            pingThread.start();

            // Tell the server who we are. Until this packet arrives, the server
            // does not count us as a chat participant - and if it is lost, the
            // server never will.
            sendToServer("JOIN:" + name);

        } catch (IOException ex) {
            // This only fires for a bad hostname or a local socket problem.
            // It does NOT mean "the server is unreachable": UDP cannot tell us
            // that.
            JOptionPane.showMessageDialog(frame,
                    "Could not set up UDP socket for " + ip + ":" + port + "\n" + ex.getMessage());
        }
    }

    /**
     * Runs on a background thread: receives one packet at a time from the
     * server until our socket is closed.
     * WHY it exists: incoming messages can arrive at any moment, so something
     * has to be waiting for them all the time.
     */
    private void receiveLoop() {
        try {
            while (true) {
                // A fresh empty box for each packet.
                byte[] buffer = new byte[BUFFER_SIZE];
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);

                // KEY CONCEPT: receive() blocks until one whole packet arrives.
                // UDP delivers complete packets, so unlike TCP there is no need
                // to look for newlines or reassemble a stream - but equally,
                // there is no guarantee a packet ever arrives.
                socket.receive(packet);

                // getLength() is how many bytes actually arrived; the rest of
                // the 1024-byte buffer is empty and must not be included.
                String message = new String(packet.getData(), 0, packet.getLength(),
                        StandardCharsets.UTF_8);

                handleMessage(message);
            }
        } catch (IOException e) {
            // Normal case: our own disconnect() closed the socket, which makes
            // the blocked receive() throw. Only report it if we did not expect
            // it.
            if (connected) {
                disconnect("*** Receiving stopped: " + e.getMessage());
            }
        }
    }

    /**
     * Runs on a background thread: sends a small PING every few seconds.
     * WHY it exists: it is the only way a UDP server can tell that we are still
     * here. The TCP client has no equivalent method, because a TCP connection
     * proves by itself that both sides are alive.
     */
    private void pingLoop() {
        while (connected) {
            try {
                Thread.sleep(PING_EVERY_MS);
            } catch (InterruptedException e) {
                return; // the program is shutting down
            }
            if (connected) {
                // A tiny packet whose only job is to refresh our timer in the
                // server's client list.
                sendToServer("PING:" + name);
            }
        }
    }

    /**
     * Decides what one received protocol message means and updates the GUI.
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
            // enable or disable the Send button. Receiving this is also our
            // only proof that the server actually exists.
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

        // KEY CONCEPT: we fire one packet at the server. The server will echo it
        // to everybody, including us, so we deliberately do NOT add it to our
        // own chat area here. If this packet is lost, nobody - not even us -
        // will ever see the message, and nothing will warn us.
        sendToServer("MSG:" + name + ":" + text);

        messageField.setText(""); // clear the box, ready for the next message
    }

    /**
     * Sends one protocol line to the server as a single UDP packet.
     * WHY it exists: it hides the "turn text into bytes, wrap in a packet,
     * address it, fire it off" ritual that UDP needs for every single message.
     * The TCP client needs no such method, because there a single
     * out.println() writes into an already-connected stream.
     */
    private void sendToServer(String message) {
        try {
            // KEY CONCEPT: UDP sends BYTES, not text, so we convert first.
            byte[] data = message.getBytes(StandardCharsets.UTF_8);

            // KEY CONCEPT: every packet carries the destination address and port
            // written on it, because there is no connection to send it "down".
            DatagramPacket packet = new DatagramPacket(data, data.length,
                    serverAddress, serverPort);

            // KEY CONCEPT: send() returns as soon as the operating system has
            // taken the packet. It does NOT wait for the server to receive it,
            // and it does NOT fail if the server is switched off.
            socket.send(packet);
        } catch (IOException e) {
            appendChat("*** Could not send: " + e.getMessage());
        }
    }

    /**
     * Closes our socket, politely telling the server first.
     * WHY it exists: it is called from the Disconnect button, from the window's
     * close box, and from receiveLoop when something goes wrong, so all three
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

        // KEY CONCEPT: send LEAVE while we are still "connected", because
        // sendToServer needs the socket to be open. Order matters here.
        sendToServer("LEAVE:" + name);

        connected = false;  // stops pingLoop and silences receiveLoop
        socket.close();     // also wakes up the blocked receive()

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
        // thread (something went wrong), so route it through invokeLater.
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
     * WHY it exists: it is called from several threads, and it hides the
     * invokeLater detail so the rest of the code stays readable.
     */
    private void appendChat(String text) {
        // KEY CONCEPT: Swing components may only be touched by the Swing thread
        // (the Event Dispatch Thread). Packets arrive on the receive thread, so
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
