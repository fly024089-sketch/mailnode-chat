package com.hhhj.mailnode.desktop;

import com.hhhj.mailnode.core.CryptoBox;
import com.hhhj.mailnode.core.CryptoIdentity;
import com.hhhj.mailnode.core.Diagnostics;
import com.hhhj.mailnode.core.Discovery;
import com.hhhj.mailnode.core.MailCodec;
import com.hhhj.mailnode.core.MailNodeEngine;
import com.hhhj.mailnode.core.Models;
import com.hhhj.mailnode.core.ProviderPresets;
import com.hhhj.mailnode.core.Store;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JDialog;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JPasswordField;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.RenderingHints;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;

/**
 * 邮聊 MailNode desktop (Windows / Linux, same jar).
 * Data directory: $MAILNODE_HOME, else ~/.mailnode
 * (portable launchers set MAILNODE_HOME to a data/ folder beside the app).
 */
public class Main {
    static final Color ACCENT = new Color(0x24, 0x81, 0xCC);
    static final Color ACCENT_DARK = new Color(0x1B, 0x6C, 0xAD);
    static final Color BG = new Color(0xF4, 0xF6, 0xF8);
    static final Color CHAT_BG = new Color(0xE3, 0xEA, 0xEF);
    static final Color MINE_BUBBLE = new Color(0xEE, 0xFF, 0xDE);
    static final Color TEXT = new Color(0x1A, 0x1A, 0x1A);
    static final Color MUTED = new Color(0x70, 0x79, 0x8A);
    static final Color BORDER = new Color(0xDD, 0xE3, 0xE8);
    static final Color[] AVATAR_COLORS = {
            new Color(0xE1, 0x70, 0x76), new Color(0xED, 0xA8, 0x6C),
            new Color(0xA6, 0x95, 0xE7), new Color(0x7B, 0xC8, 0x62),
            new Color(0x6E, 0xC9, 0xCB), new Color(0x65, 0xA5, 0xDD),
            new Color(0xEE, 0x7A, 0xAE)
    };

    private MailNodeEngine engine;
    private JFrame frame;
    private JPanel contactsPanel;
    private JPanel messagesPanel;
    private JScrollPane messagesScroll;
    private JLabel chatTitle;
    private JLabel chatSubtitle;
    private JLabel statusLabel;
    private JTextField searchField;
    private JTextArea inputArea;
    private String currentPeer = "";
    private Timer pollTimer;
    private String screenshotPath = null;

    public static void main(String[] args) throws Exception {
        String dataDir = null;
        String screenshot = null;
        for (int i = 0; i < args.length; i++) {
            if ("--selftest".equals(args[i])) {
                System.exit(selftest());
            } else if ("--data".equals(args[i]) && i + 1 < args.length) {
                dataDir = args[++i];
            } else if ("--screenshot".equals(args[i]) && i + 1 < args.length) {
                screenshot = args[++i];
            }
        }
        if (dataDir == null) {
            String env = System.getenv("MAILNODE_HOME");
            dataDir = env != null && env.length() > 0
                    ? env : new File(System.getProperty("user.home"), ".mailnode").getPath();
        }
        final File storeFile = new File(dataDir, "mailnode.json");
        final String shot = screenshot;
        SwingUtilities.invokeLater(new Runnable() {
            public void run() {
                Main app = new Main();
                app.screenshotPath = shot;
                app.start(storeFile);
            }
        });
    }

    /** Headless core checks; prints PASS/FAIL and returns exit code. */
    static int selftest() {
        int failures = 0;
        try {
            Models.Account qq = new Models.Account();
            qq.email = "a@qq.com";
            ProviderPresets.applyTo(qq);
            failures += check("preset-qq", "imap.qq.com".equals(qq.imapHost));
            String enc = MailCodec.encodeHeaderWord("中文昵称");
            failures += check("encoded-word", "中文昵称".equals(MailCodec.decodeHeaderWords(enc)));
            CryptoIdentity id = CryptoIdentity.generate();
            String payload = CryptoIdentity.canonical("id1", "a@x.com", "b@y.com", 123L, "你好");
            String sig = id.sign(payload);
            failures += check("sign-verify", CryptoIdentity.verify(id.publicKeyB64, payload, sig));
            failures += check("sign-tamper-rejected",
                    !CryptoIdentity.verify(id.publicKeyB64, payload + "x", sig));
            File tmp = File.createTempFile("mailnode-selftest", ".json");
            tmp.delete();
            Store store = new Store(tmp);
            Models.Message m = new Models.Message();
            m.peerEmail = "b@y.com";
            m.body = "持久化";
            store.addMessage(m);
            Store reloaded = new Store(tmp);
            failures += check("store-persistence", reloaded.messages.size() == 1);
            tmp.delete();
            MailNodeEngine engine = new MailNodeEngine(
                    new File(System.getProperty("java.io.tmpdir"), "mailnode-selftest-engine.json"));
            Models.Account acc = new Models.Account();
            acc.email = "self@test.local";
            acc.nickname = "自检";
            engine.store().nodePort = 0;
            engine.store().discoveryPort = 40311;
            engine.store().publicNodeEnabled = false;
            engine.store().syncEnabled = false;
            engine.completeLogin(acc);
            CryptoIdentity peer = CryptoIdentity.generate();
            java.util.Map<String, Object> cipher =
                    CryptoBox.encryptFor(peer.publicKeyB64, "秘密正文");
            failures += check("ecdh-envelope",
                    "秘密正文".equals(CryptoBox.decryptWith(peer, cipher))
                            && !cipher.toString().contains("秘密正文"));
            java.util.Map<String, Object> syncCipher =
                    CryptoBox.encryptSync("a@qq.com", "code123", "{\"x\":1}");
            failures += check("sync-cipher",
                    "{\"x\":1}".equals(CryptoBox.decryptSync("a@qq.com", "code123", syncCipher)));
            failures += check("topic-hash",
                    CryptoBox.sha256Hex("a@qq.com").length() == 64);
            failures += check("node-server-starts", engine.isNodeRunning() && engine.nodePort() > 0);
            engine.shutdown();
        } catch (Exception e) {
            System.out.println("FAIL exception: " + e);
            failures++;
        }
        System.out.println(failures == 0 ? "SELFTEST OK" : "SELFTEST FAILED (" + failures + ")");
        return failures == 0 ? 0 : 1;
    }

    private static int check(String name, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        return ok ? 0 : 1;
    }

    private void start(File storeFile) {
        engine = new MailNodeEngine(storeFile);
        String os = System.getProperty("os.name", "Desktop");
        engine.setPlatform(os.toLowerCase().contains("win") ? "Windows" : "Linux",
                System.getProperty("user.name", "电脑"));
        engine.setListener(new MailNodeEngine.Listener() {
            public void onMessagesChanged() {
                SwingUtilities.invokeLater(new Runnable() {
                    public void run() { refreshContacts(); refreshMessages(false); }
                });
            }
            public void onPeersChanged() {
                SwingUtilities.invokeLater(new Runnable() {
                    public void run() { refreshContacts(); updateChatHeader(); }
                });
            }
            public void onNewIncoming(final Models.Message message) {
                SwingUtilities.invokeLater(new Runnable() {
                    public void run() {
                        setStatus("收到新消息：" + message.peerEmail);
                    }
                });
            }
            public void onStatus(final String status) {
                SwingUtilities.invokeLater(new Runnable() {
                    public void run() { setStatus(status); }
                });
            }
        });
        frame = new JFrame("邮聊 MailNode");
        frame.setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        frame.setSize(1020, 660);
        frame.setMinimumSize(new Dimension(760, 520));
        frame.setLocationRelativeTo(null);
        frame.addWindowListener(new WindowAdapter() {
            public void windowClosing(WindowEvent e) {
                engine.shutdown();
            }
        });
        if (engine.isLoggedIn()) {
            showMain();
            engine.startNodeServices();
            startPolling();
            pollNow();
        } else {
            showLogin();
        }
        frame.setVisible(true);
        if (screenshotPath != null) {
            Timer t = new Timer(1800, new ActionListener() {
                public void actionPerformed(ActionEvent e) {
                    captureScreenshot(screenshotPath);
                    System.exit(0);
                }
            });
            t.setRepeats(false);
            t.start();
        }
    }

    private void captureScreenshot(String path) {
        try {
            java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(
                    frame.getWidth(), frame.getHeight(), java.awt.image.BufferedImage.TYPE_INT_RGB);
            Graphics2D g = img.createGraphics();
            frame.paintAll(g);
            g.dispose();
            javax.imageio.ImageIO.write(img, "png", new File(path));
            System.out.println("screenshot saved: " + path);
        } catch (Exception e) {
            System.out.println("screenshot failed: " + e);
        }
    }

    // ---------------- login ----------------

    private void showLogin() {
        JPanel root = new JPanel(new GridBagLayout());
        root.setBackground(BG);
        JPanel card = new JPanel();
        card.setLayout(new BoxLayout(card, BoxLayout.Y_AXIS));
        card.setBackground(Color.WHITE);
        card.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(BORDER),
                BorderFactory.createEmptyBorder(28, 36, 28, 36)));
        card.setPreferredSize(new Dimension(460, 620));

        JLabel title = new JLabel("✉ 邮聊 MailNode");
        title.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 28));
        title.setForeground(ACCENT);
        title.setAlignmentX(Component.LEFT_ALIGNMENT);
        card.add(title);
        card.add(Box.createVerticalStrut(6));
        JLabel sub = new JLabel("<html>用你自己的邮箱聊天 · 没有中心服务器<br>"
                + "装上软件，你就是一个节点</html>");
        sub.setForeground(MUTED);
        sub.setAlignmentX(Component.LEFT_ALIGNMENT);
        card.add(sub);
        card.add(Box.createVerticalStrut(18));

        final JTextField emailField = textField("邮箱地址，如 you@qq.com");
        final JTextField nickField = textField("昵称（选填）");
        final JPasswordField passField = new JPasswordField();
        passField.setBorder(fieldBorder("授权码 / 应用专用密码"));
        passField.setMaximumSize(new Dimension(Integer.MAX_VALUE, 44));
        final JLabel hint = new JLabel("<html>没有官方服务器，所以没有验证码登录："
                + "请填邮箱的授权码/应用专用密码。<br>QQ邮箱：mail.qq.com → 设置 → 账户 → "
                + "开启 IMAP/SMTP 服务 → 生成 16 位授权码（不是 QQ 密码）。</html>");
        hint.setForeground(new Color(0xB0, 0x6A, 0x00));
        hint.setAlignmentX(Component.LEFT_ALIGNMENT);

        card.add(label("邮箱"));
        card.add(emailField);
        card.add(Box.createVerticalStrut(10));
        card.add(label("昵称"));
        card.add(nickField);
        card.add(Box.createVerticalStrut(10));
        card.add(label("授权码 / 应用专用密码"));
        card.add(passField);
        card.add(Box.createVerticalStrut(8));
        card.add(hint);
        card.add(Box.createVerticalStrut(12));

        final JPanel advanced = new JPanel();
        advanced.setLayout(new BoxLayout(advanced, BoxLayout.Y_AXIS));
        advanced.setBackground(Color.WHITE);
        advanced.setAlignmentX(Component.LEFT_ALIGNMENT);
        final JTextField imapHost = textField("IMAP 服务器");
        final JTextField imapPort = textField("993");
        final JTextField smtpHost = textField("SMTP 服务器");
        final JTextField smtpPort = textField("465");
        final JComboBox<String> imapSec = new JComboBox<String>(
                new String[]{Models.SEC_SSL, Models.SEC_STARTTLS, Models.SEC_NONE});
        final JComboBox<String> smtpSec = new JComboBox<String>(
                new String[]{Models.SEC_SSL, Models.SEC_STARTTLS, Models.SEC_NONE});
        advanced.add(label("IMAP 服务器 / 端口 / 加密"));
        advanced.add(row(imapHost, imapPort, imapSec));
        advanced.add(Box.createVerticalStrut(6));
        advanced.add(label("SMTP 服务器 / 端口 / 加密"));
        advanced.add(row(smtpHost, smtpPort, smtpSec));
        advanced.setVisible(false);
        card.add(advanced);

        final JCheckBox advToggle = new JCheckBox("高级设置（手动填写服务器）");
        advToggle.setBackground(Color.WHITE);
        advToggle.setAlignmentX(Component.LEFT_ALIGNMENT);
        advToggle.addActionListener(new ActionListener() {
            public void actionPerformed(ActionEvent e) {
                advanced.setVisible(advToggle.isSelected());
                card.revalidate();
                card.repaint();
            }
        });
        card.add(advToggle);
        card.add(Box.createVerticalStrut(14));

        final JLabel error = new JLabel(" ");
        error.setForeground(new Color(0xC0, 0x39, 0x2B));
        error.setAlignmentX(Component.LEFT_ALIGNMENT);
        card.add(error);
        card.add(Box.createVerticalStrut(8));

        final JButton loginBtn = primaryButton("登录（验证邮箱）");
        loginBtn.setAlignmentX(Component.LEFT_ALIGNMENT);
        loginBtn.setMaximumSize(new Dimension(Integer.MAX_VALUE, 46));
        card.add(loginBtn);
        card.add(Box.createVerticalStrut(12));
        JLabel note = new JLabel("<html>登录会真实连接你的邮箱服务商验证 IMAP 收信与 SMTP 发信。"
                + "授权码只保存在本机（混淆存储，非加密），建议使用可撤销的授权码。</html>");
        note.setForeground(MUTED);
        note.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 12));
        note.setAlignmentX(Component.LEFT_ALIGNMENT);
        card.add(note);

        emailField.getDocument().addDocumentListener(new DocumentListener() {
            public void insertUpdate(DocumentEvent e) { update(); }
            public void removeUpdate(DocumentEvent e) { update(); }
            public void changedUpdate(DocumentEvent e) { update(); }
            private void update() {
                String email = emailField.getText().trim();
                if (email.contains("@")) {
                    hint.setText("<html>" + ProviderPresets.hintFor(email) + "</html>");
                    Models.Account probe = new Models.Account();
                    probe.email = email;
                    ProviderPresets.applyTo(probe);
                    imapHost.setText(probe.imapHost);
                    imapPort.setText(String.valueOf(probe.imapPort));
                    imapSec.setSelectedItem(probe.imapSecurity);
                    smtpHost.setText(probe.smtpHost);
                    smtpPort.setText(String.valueOf(probe.smtpPort));
                    smtpSec.setSelectedItem(probe.smtpSecurity);
                }
            }
        });

        loginBtn.addActionListener(new ActionListener() {
            public void actionPerformed(ActionEvent e) {
                final String email = emailField.getText().trim().toLowerCase();
                final String password = new String(passField.getPassword());
                if (!email.contains("@") || password.length() == 0) {
                    error.setText("请填写邮箱和授权码/应用专用密码");
                    return;
                }
                final Models.Account account = new Models.Account();
                account.email = email;
                account.nickname = nickField.getText().trim();
                account.password = password;
                ProviderPresets.applyTo(account);
                if (advToggle.isSelected()) {
                    account.imapHost = imapHost.getText().trim();
                    account.imapPort = parsePort(imapPort.getText(), 993);
                    account.imapSecurity = String.valueOf(imapSec.getSelectedItem());
                    account.smtpHost = smtpHost.getText().trim();
                    account.smtpPort = parsePort(smtpPort.getText(), 465);
                    account.smtpSecurity = String.valueOf(smtpSec.getSelectedItem());
                }
                loginBtn.setEnabled(false);
                loginBtn.setText("正在验证邮箱…");
                error.setText(" ");
                new Thread(new Runnable() {
                    public void run() {
                        final MailNodeEngine.LoginResult result = engine.testLogin(account);
                        SwingUtilities.invokeLater(new Runnable() {
                            public void run() {
                                loginBtn.setEnabled(true);
                                loginBtn.setText("登录（验证邮箱）");
                                if (result.ok) {
                                    engine.completeLogin(account);
                                    showMain();
                                    startPolling();
                                    pollNow();
                                } else {
                                    error.setText("<html>" + escape(result.error) + "</html>");
                                }
                            }
                        });
                    }
                }).start();
            }
        });

        root.add(card);
        frame.setContentPane(root);
        frame.revalidate();
    }

    // ---------------- main ----------------

    private void showMain() {
        JPanel root = new JPanel(new BorderLayout());

        // Left column
        JPanel left = new JPanel(new BorderLayout());
        left.setBackground(Color.WHITE);
        JPanel leftHeader = new JPanel(new BorderLayout(10, 0));
        leftHeader.setBackground(Color.WHITE);
        leftHeader.setBorder(BorderFactory.createEmptyBorder(12, 14, 8, 14));
        leftHeader.add(new Avatar(engine.myNickname(), 44), BorderLayout.WEST);
        JPanel meTexts = new JPanel();
        meTexts.setLayout(new BoxLayout(meTexts, BoxLayout.Y_AXIS));
        meTexts.setBackground(Color.WHITE);
        JLabel meName = new JLabel(engine.myNickname());
        meName.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 16));
        JLabel meMail = new JLabel(engine.myEmail());
        meMail.setForeground(MUTED);
        meMail.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 12));
        meTexts.add(meName);
        meTexts.add(meMail);
        leftHeader.add(meTexts, BorderLayout.CENTER);
        JButton refreshBtn = smallButton("⟳ 刷新");
        refreshBtn.addActionListener(new ActionListener() {
            public void actionPerformed(ActionEvent e) { pollNow(); }
        });
        leftHeader.add(refreshBtn, BorderLayout.EAST);
        left.add(leftHeader, BorderLayout.NORTH);

        JPanel searchWrap = new JPanel(new BorderLayout());
        searchWrap.setBackground(Color.WHITE);
        searchWrap.setBorder(BorderFactory.createEmptyBorder(0, 12, 10, 12));
        searchField = new JTextField();
        searchField.setBorder(fieldBorder("搜索联系人"));
        searchField.getDocument().addDocumentListener(new DocumentListener() {
            public void insertUpdate(DocumentEvent e) { refreshContacts(); }
            public void removeUpdate(DocumentEvent e) { refreshContacts(); }
            public void changedUpdate(DocumentEvent e) { refreshContacts(); }
        });
        searchWrap.add(searchField, BorderLayout.CENTER);
        // search + contacts stacked
        JPanel leftCenter = new JPanel(new BorderLayout());
        leftCenter.setBackground(Color.WHITE);
        leftCenter.add(searchWrap, BorderLayout.NORTH);
        contactsPanel = new JPanel();
        contactsPanel.setLayout(new BoxLayout(contactsPanel, BoxLayout.Y_AXIS));
        contactsPanel.setBackground(Color.WHITE);
        JScrollPane contactsScroll = new JScrollPane(contactsPanel);
        contactsScroll.setBorder(BorderFactory.createEmptyBorder());
        contactsScroll.setHorizontalScrollBarPolicy(
                JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
        contactsScroll.getVerticalScrollBar().setUnitIncrement(16);
        leftCenter.add(contactsScroll, BorderLayout.CENTER);
        left.add(leftCenter, BorderLayout.CENTER);

        JPanel leftBottom = new JPanel(new FlowLayout(FlowLayout.CENTER, 8, 10));
        leftBottom.setBackground(Color.WHITE);
        leftBottom.setBorder(BorderFactory.createMatteBorder(1, 0, 0, 0, BORDER));
        JButton addBtn = smallButton("＋ 联系人");
        addBtn.addActionListener(new ActionListener() {
            public void actionPerformed(ActionEvent e) { showAddContact(); }
        });
        JButton nodeBtn = smallButton("节点");
        nodeBtn.addActionListener(new ActionListener() {
            public void actionPerformed(ActionEvent e) { showNodeDialog(); }
        });
        JButton syncBtn = smallButton("Sync");
        syncBtn.addActionListener(new ActionListener() {
            public void actionPerformed(ActionEvent e) { showSyncDialog(); }
        });
        JButton settingsBtn = smallButton("设置");
        settingsBtn.addActionListener(new ActionListener() {
            public void actionPerformed(ActionEvent e) { showSettings(); }
        });
        leftBottom.add(addBtn);
        leftBottom.add(nodeBtn);
        leftBottom.add(syncBtn);
        leftBottom.add(settingsBtn);
        left.add(leftBottom, BorderLayout.SOUTH);
        left.setPreferredSize(new Dimension(330, 0));

        // Right column
        JPanel right = new JPanel(new BorderLayout());
        right.setBackground(CHAT_BG);
        JPanel chatHeader = new JPanel(new BorderLayout());
        chatHeader.setBackground(Color.WHITE);
        chatHeader.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, BORDER),
                BorderFactory.createEmptyBorder(10, 16, 10, 16)));
        JPanel chatTexts = new JPanel();
        chatTexts.setLayout(new BoxLayout(chatTexts, BoxLayout.Y_AXIS));
        chatTexts.setBackground(Color.WHITE);
        chatTitle = new JLabel("邮聊 MailNode");
        chatTitle.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 16));
        chatSubtitle = new JLabel("选择左侧联系人开始聊天，或添加新联系人");
        chatSubtitle.setForeground(MUTED);
        chatSubtitle.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 12));
        chatTexts.add(chatTitle);
        chatTexts.add(chatSubtitle);
        chatHeader.add(chatTexts, BorderLayout.CENTER);
        statusLabel = new JLabel(engine.mqttStatus());
        statusLabel.setForeground(ACCENT);
        statusLabel.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 12));
        chatHeader.add(statusLabel, BorderLayout.EAST);
        right.add(chatHeader, BorderLayout.NORTH);

        messagesPanel = new JPanel();
        messagesPanel.setLayout(new BoxLayout(messagesPanel, BoxLayout.Y_AXIS));
        messagesPanel.setBackground(CHAT_BG);
        messagesPanel.setBorder(BorderFactory.createEmptyBorder(14, 18, 14, 18));
        messagesScroll = new JScrollPane(messagesPanel);
        messagesScroll.setBorder(BorderFactory.createEmptyBorder());
        messagesScroll.getVerticalScrollBar().setUnitIncrement(18);
        right.add(messagesScroll, BorderLayout.CENTER);

        JPanel inputWrap = new JPanel(new BorderLayout(10, 0));
        inputWrap.setBackground(Color.WHITE);
        inputWrap.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(1, 0, 0, 0, BORDER),
                BorderFactory.createEmptyBorder(10, 14, 10, 14)));
        inputArea = new JTextArea(2, 30);
        inputArea.setLineWrap(true);
        inputArea.setWrapStyleWord(true);
        inputArea.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 15));
        inputArea.setBorder(fieldBorder("输入消息，Enter 发送，Shift+Enter 换行"));
        inputArea.addKeyListener(new KeyAdapter() {
            public void keyPressed(KeyEvent e) {
                if (e.getKeyCode() == KeyEvent.VK_ENTER && !e.isShiftDown()) {
                    e.consume();
                    sendCurrent();
                }
            }
        });
        inputWrap.add(new JScrollPane(inputArea), BorderLayout.CENTER);
        JButton sendBtn = primaryButton("发送");
        sendBtn.setPreferredSize(new Dimension(84, 44));
        sendBtn.addActionListener(new ActionListener() {
            public void actionPerformed(ActionEvent e) { sendCurrent(); }
        });
        inputWrap.add(sendBtn, BorderLayout.EAST);
        right.add(inputWrap, BorderLayout.SOUTH);

        JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, left, right);
        split.setDividerLocation(330);
        split.setDividerSize(1);
        split.setBorder(BorderFactory.createEmptyBorder());
        root.add(split, BorderLayout.CENTER);
        frame.setContentPane(root);
        frame.revalidate();
        if (currentPeer.length() == 0) {
            List<Models.Contact> existing = engine.store().sortedContacts();
            if (!existing.isEmpty()) currentPeer = existing.get(0).email;
        }
        updateChatHeader();
        refreshContacts();
        refreshMessages(true);
    }

    private void refreshContacts() {
        if (contactsPanel == null) return;
        String query = searchField == null ? "" : searchField.getText().trim().toLowerCase();
        contactsPanel.removeAll();
        List<Models.Contact> contacts = engine.store().sortedContacts();
        int shown = 0;
        for (final Models.Contact c : contacts) {
            if (query.length() > 0
                    && !c.email.toLowerCase().contains(query)
                    && !c.displayName().toLowerCase().contains(query)) continue;
            shown++;
            contactsPanel.add(contactRow(c));
        }
        if (shown == 0) {
            JLabel empty = new JLabel("<html><div style='text-align:center'>暂无联系人<br>"
                    + "点下方「＋ 联系人」<br>用对方邮箱添加</div></html>");
            empty.setForeground(MUTED);
            empty.setAlignmentX(Component.CENTER_ALIGNMENT);
            empty.setBorder(BorderFactory.createEmptyBorder(40, 20, 20, 20));
            contactsPanel.add(empty);
        }
        contactsPanel.add(Box.createVerticalGlue());
        contactsPanel.revalidate();
        contactsPanel.repaint();
    }

    private JPanel contactRow(final Models.Contact c) {
        JPanel row = new JPanel(new BorderLayout(10, 0));
        boolean selected = c.email.equals(currentPeer);
        row.setBackground(selected ? new Color(0xE8, 0xF2, 0xFA) : Color.WHITE);
        row.setBorder(BorderFactory.createEmptyBorder(9, 14, 9, 14));
        row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 68));
        row.setPreferredSize(new Dimension(316, 68));
        row.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        row.add(new Avatar(c.displayName(), 46), BorderLayout.WEST);

        JPanel texts = new JPanel();
        texts.setLayout(new BoxLayout(texts, BoxLayout.Y_AXIS));
        texts.setBackground(row.getBackground());
        JPanel nameLine = new JPanel(new BorderLayout());
        nameLine.setAlignmentX(Component.LEFT_ALIGNMENT);
        nameLine.setBackground(row.getBackground());
        JLabel name = new JLabel(c.displayName()
                + (engine.isPeerOnline(c.email) ? "  ●" : ""));
        name.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 15));
        if (engine.isPeerOnline(c.email)) name.setForeground(new Color(0x2E, 0x7D, 0x32));
        nameLine.add(name, BorderLayout.WEST);
        Models.Message last = engine.store().lastMessageFor(c.email);
        JLabel time = new JLabel(last == null ? "" : formatTime(last.timestamp));
        time.setForeground(MUTED);
        time.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 11));
        nameLine.add(time, BorderLayout.EAST);
        texts.add(nameLine);
        String preview = last == null ? c.email + " · " + engine.channelStatus(c.email)
                : (last.outgoing ? "我: " : "") + last.body.replace('\n', ' ');
        if (preview.length() > 22) preview = preview.substring(0, 22) + "…";
        JLabel previewLabel = new JLabel(preview);
        previewLabel.setAlignmentX(Component.LEFT_ALIGNMENT);
        previewLabel.setForeground(MUTED);
        previewLabel.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 13));
        texts.add(previewLabel);
        row.add(texts, BorderLayout.CENTER);

        int unread = engine.store().unreadFor(c.email);
        if (unread > 0) {
            JLabel badge = new JLabel(" " + unread + " ");
            badge.setOpaque(true);
            badge.setBackground(new Color(0x5D, 0xC8, 0x6A));
            badge.setForeground(Color.WHITE);
            badge.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 12));
            row.add(badge, BorderLayout.EAST);
        }
        row.addMouseListener(new MouseAdapter() {
            public void mouseClicked(MouseEvent e) {
                currentPeer = c.email;
                engine.store().markRead(c.email);
                updateChatHeader();
                refreshContacts();
                refreshMessages(true);
            }
        });
        return row;
    }

    private void updateChatHeader() {
        if (chatTitle == null) return;
        if (currentPeer.length() == 0) {
            chatTitle.setText("邮聊 MailNode");
            chatSubtitle.setText("选择左侧联系人开始聊天，或添加新联系人");
            return;
        }
        Models.Contact c = engine.store().contacts.get(currentPeer);
        chatTitle.setText(c == null ? currentPeer : c.displayName());
        boolean online = engine.isPeerOnline(currentPeer);
        chatSubtitle.setText(currentPeer + " · " + engine.channelStatus(currentPeer));
    }

    private void refreshMessages(boolean scrollToBottom) {
        if (messagesPanel == null) return;
        messagesPanel.removeAll();
        if (currentPeer.length() == 0) {
            JLabel welcome = new JLabel("<html><div style='text-align:center'>"
                    + "<b>欢迎使用邮聊 MailNode</b><br><br>"
                    + "没有中心服务器：消息要么直连对方节点，<br>"
                    + "要么通过你们各自的邮箱投递。<br><br>"
                    + "添加联系人（对方邮箱）即可开始聊天。</div></html>");
            welcome.setForeground(MUTED);
            welcome.setAlignmentX(Component.CENTER_ALIGNMENT);
            welcome.setBorder(BorderFactory.createEmptyBorder(60, 20, 20, 20));
            messagesPanel.add(welcome);
        } else {
            List<Models.Message> msgs = engine.store().messagesFor(currentPeer);
            if (msgs.isEmpty()) {
                JLabel empty = new JLabel("还没有消息，发第一条吧");
                empty.setForeground(MUTED);
                empty.setAlignmentX(Component.CENTER_ALIGNMENT);
                empty.setBorder(BorderFactory.createEmptyBorder(40, 20, 20, 20));
                messagesPanel.add(empty);
            }
            for (Models.Message m : msgs) {
                messagesPanel.add(bubbleRow(m));
                messagesPanel.add(Box.createVerticalStrut(8));
            }
        }
        messagesPanel.add(Box.createVerticalGlue());
        messagesPanel.revalidate();
        messagesPanel.repaint();
        if (scrollToBottom) {
            SwingUtilities.invokeLater(new Runnable() {
                public void run() {
                    javax.swing.JScrollBar bar = messagesScroll.getVerticalScrollBar();
                    bar.setValue(bar.getMaximum());
                }
            });
        }
    }

    private JPanel bubbleRow(final Models.Message m) {
        JPanel row = new JPanel(new BorderLayout());
        row.setBackground(CHAT_BG);
        row.setMaximumSize(new Dimension(Integer.MAX_VALUE, Integer.MAX_VALUE));

        JPanel bubble = new JPanel();
        bubble.setLayout(new BoxLayout(bubble, BoxLayout.Y_AXIS));
        bubble.setBackground(m.outgoing ? MINE_BUBBLE : Color.WHITE);
        bubble.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(m.outgoing
                        ? new Color(0xD3, 0xE8, 0xC0) : BORDER),
                BorderFactory.createEmptyBorder(8, 12, 6, 12)));

        JTextArea body = new JTextArea(m.body);
        body.setEditable(false);
        body.setLineWrap(true);
        body.setWrapStyleWord(true);
        body.setOpaque(false);
        body.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 15));
        body.setForeground(TEXT);
        int cols = Math.min(34, Math.max(10, m.body.length()));
        body.setColumns(cols);
        bubble.add(body);

        String meta = formatTime(m.timestamp);
        if (m.outgoing) {
            if (Models.Message.STATUS_SENDING.equals(m.status)) meta += " · 发送中…";
            else if (Models.Message.STATUS_SENT.equals(m.status)) {
                meta += " · 已发送（" + Models.viaLabel(m.via) + "）";
            } else if (Models.Message.STATUS_FAILED.equals(m.status)) {
                meta += " · 发送失败" + (m.error.length() > 0 ? "：" + m.error : "");
            }
        } else {
            meta += " · " + Models.viaLabel(m.via);
        }
        if (!m.verified) meta += " · ⚠ 未验证签名";
        JLabel metaLabel = new JLabel("<html>" + escapeHtml(meta) + "</html>");
        metaLabel.setForeground(MUTED);
        metaLabel.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 11));
        metaLabel.setAlignmentX(m.outgoing ? Component.RIGHT_ALIGNMENT : Component.LEFT_ALIGNMENT);
        bubble.add(metaLabel);

        if (m.outgoing && Models.Message.STATUS_FAILED.equals(m.status)) {
            JButton retry = smallButton("重试发送");
            retry.setAlignmentX(Component.RIGHT_ALIGNMENT);
            retry.addActionListener(new ActionListener() {
                public void actionPerformed(ActionEvent e) {
                    m.status = Models.Message.STATUS_SENDING;
                    engine.store().save();
                    refreshMessages(false);
                    engine.sendMessage(m);
                }
            });
            bubble.add(retry);
            if (m.error != null && m.error.length() > 0) {
                JLabel err = new JLabel("<html>" + escape(m.error) + "</html>");
                err.setForeground(new Color(0xC0, 0x39, 0x2B));
                err.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 11));
                bubble.add(err);
            }
        }

        if (m.outgoing) {
            row.add(bubble, BorderLayout.EAST);
        } else {
            JPanel withAvatar = new JPanel(new BorderLayout(8, 0));
            withAvatar.setBackground(CHAT_BG);
            Models.Contact c = engine.store().contacts.get(m.peerEmail);
            withAvatar.add(new Avatar(c == null ? m.peerEmail : c.displayName(), 34),
                    BorderLayout.WEST);
            withAvatar.add(bubble, BorderLayout.CENTER);
            row.add(withAvatar, BorderLayout.WEST);
        }
        return row;
    }

    private void sendCurrent() {
        String text = inputArea.getText().trim();
        if (text.length() == 0) return;
        if (currentPeer.length() == 0) {
            JOptionPane.showMessageDialog(frame, "请先在左侧选择或添加联系人");
            return;
        }
        inputArea.setText("");
        engine.sendText(currentPeer, text);
        refreshMessages(true);
    }

    // ---------------- polling ----------------

    private void startPolling() {
        if (pollTimer != null) pollTimer.stop();
        int seconds = Math.max(10, engine.store().pollSeconds);
        pollTimer = new Timer(seconds * 1000, new ActionListener() {
            public void actionPerformed(ActionEvent e) { pollNow(); }
        });
        pollTimer.start();
    }

    private void pollNow() {
        if (!engine.isLoggedIn()) return;
        setStatus("正在收取邮件…");
        new Thread(new Runnable() {
            public void run() {
                try {
                    final int added = engine.pollInbox();
                    SwingUtilities.invokeLater(new Runnable() {
                        public void run() {
                            String err = engine.store().lastPollError;
                            setStatus(err.length() > 0 ? "收信失败：" + err
                                    : added > 0 ? "收到 " + added + " 条新消息"
                                    : "已同步 " + new SimpleDateFormat("HH:mm:ss").format(new Date())
                                    + (engine.isNodeRunning()
                                    ? " · 节点 :" + engine.nodePort() : ""));
                            refreshContacts();
                            refreshMessages(false);
                        }
                    });
                } catch (final Exception ex) {
                    SwingUtilities.invokeLater(new Runnable() {
                        public void run() {
                            setStatus("收信失败：" + ex.getMessage());
                        }
                    });
                }
            }
        }).start();
    }

    private void setStatus(String s) {
        if (statusLabel != null) statusLabel.setText(s);
    }

    // ---------------- dialogs ----------------

    private void showAddContact() {
        final JTextField email = new JTextField();
        final JTextField nick = new JTextField();
        Object[] fields = {"对方邮箱：", email, "昵称（选填）：", nick};
        int r = JOptionPane.showConfirmDialog(frame, fields, "添加联系人",
                JOptionPane.OK_CANCEL_OPTION);
        if (r != JOptionPane.OK_OPTION) return;
        String e = email.getText().trim().toLowerCase();
        if (!MailNodeEngine.isValidEmail(e)) {
            JOptionPane.showMessageDialog(frame, "邮箱格式不正确，请核对完整地址");
            return;
        }
        if (e.equals(engine.myEmail())) {
            JOptionPane.showMessageDialog(frame, "不能添加自己（自测请用设置里的双账号自测）");
            return;
        }
        int confirm = JOptionPane.showConfirmDialog(frame,
                "对方完整邮箱：\n" + e + "\n\n请逐字核对，填错将收不到消息。",
                "确认联系人邮箱", JOptionPane.OK_CANCEL_OPTION);
        if (confirm != JOptionPane.OK_OPTION) return;
        engine.addContact(e, nick.getText().trim());
        currentPeer = e;
        updateChatHeader();
        refreshContacts();
        refreshMessages(true);
    }

    private String pollStatusText() {
        StringBuilder sb = new StringBuilder();
        sb.append(engine.store().lastPollAt > 0
                ? "上次收信 " + formatTime(engine.store().lastPollAt) : "尚未收信");
        if (engine.store().lastPollError.length() > 0) {
            sb.append(" · 失败：").append(engine.store().lastPollError);
        } else if (engine.store().lastPollAt > 0) {
            sb.append(" · 成功");
        }
        if (engine.store().lastPollStats.length() > 0) {
            sb.append("\n").append(engine.store().lastPollStats);
        }
        return sb.toString();
    }

    private void showTextResult(String title, String text) {
        JTextArea area = new JTextArea(text, 28, 72);
        area.setEditable(false);
        area.setLineWrap(true);
        area.setWrapStyleWord(true);
        area.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 13));
        JOptionPane.showMessageDialog(frame, new JScrollPane(area), title,
                JOptionPane.INFORMATION_MESSAGE);
    }

    private void runDiagnosticsAsync(final boolean receiveOnly) {
        setStatus("诊断运行中…");
        new Thread(new Runnable() {
            public void run() {
                final String text = Diagnostics.format(
                        Diagnostics.run(engine, !receiveOnly, null));
                SwingUtilities.invokeLater(new Runnable() {
                    public void run() {
                        setStatus("诊断完成");
                        showTextResult(receiveOnly ? "收信专项诊断" : "连接诊断", text);
                        refreshContacts();
                        refreshMessages(false);
                    }
                });
            }
        }, "mailnode-diagnostics").start();
    }

    private void runSelfTestAsync(final String target) {
        setStatus("自测运行中…");
        new Thread(new Runnable() {
            public void run() {
                final String text = Diagnostics.dualAccountSelfTest(engine, target);
                SwingUtilities.invokeLater(new Runnable() {
                    public void run() {
                        setStatus("自测完成");
                        showTextResult("双账号自测 → " + target, text);
                        refreshContacts();
                        refreshMessages(false);
                    }
                });
            }
        }, "mailnode-selftest-ui").start();
    }

    private JPanel formPanel() {
        JPanel panel = new JPanel();
        panel.setLayout(new BoxLayout(panel, BoxLayout.Y_AXIS));
        panel.setBackground(Color.WHITE);
        panel.setBorder(BorderFactory.createEmptyBorder(16, 18, 16, 18));
        return panel;
    }

    private JLabel sectionLabel(String text) {
        JLabel label = new JLabel(text);
        label.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 15));
        label.setAlignmentX(Component.LEFT_ALIGNMENT);
        label.setBorder(BorderFactory.createEmptyBorder(14, 0, 6, 0));
        return label;
    }

    private JLabel infoLabel(String text) {
        JLabel label = new JLabel("<html>" + escapeHtml(text).replace("\n", "<br>") + "</html>");
        label.setForeground(MUTED);
        label.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 13));
        label.setAlignmentX(Component.LEFT_ALIGNMENT);
        return label;
    }

    private static String escapeHtml(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;")
                .replace(">", "&gt;");
    }

    private void showNodeDialog() {
        JPanel panel = formPanel();
        panel.add(sectionLabel("🌐 公网节点（无官方服务器）"));
        panel.add(infoLabel("先 UDP 打洞公网直连，不行走公共中继（端到端加密），"
                + "再不行走邮箱；局域网直连保留。\n"
                + "我的邮箱：" + engine.myEmail() + "\n"
                + "公网中继：" + engine.mqttStatus() + "\n"
                + "公网地址(STUN)：" + (engine.publicAddress().length() > 0
                ? engine.publicAddress() : "检测中/未获取") + "\n"
                + "NAT 提示：" + engine.natHint() + "\n"
                + "局域网节点：" + (engine.isNodeRunning()
                ? "运行中 :" + engine.nodePort() : "已关闭")
                + " · UDP 端口 " + engine.store().udpPort + "\n"
                + "通道优先级：" + engine.store().channelPriority
                + " · 同时发邮箱副本：" + (engine.store().alwaysMailCopy ? "开" : "关")));

        panel.add(sectionLabel("联系人在线与通道"));
        if (engine.store().contacts.isEmpty()) {
            panel.add(infoLabel("还没有联系人。"));
        }
        for (final Models.Contact c : engine.store().contacts.values()) {
            panel.add(infoLabel((c.isOnline() ? "🟢 " : "⚪ ") + c.displayName()
                    + "  " + c.email + "\n" + engine.channelStatus(c.email)
                    + (c.udpHost.length() > 0
                    ? "\n公网候选 " + c.udpHost + ":" + c.udpPort : "")
                    + (c.lanHost.length() > 0
                    ? "\n局域网 " + c.lanHost + ":" + c.nodePort : "")
                    + (c.presenceNote.length() > 0 ? "\n⚠ " + c.presenceNote : "")));
        }

        panel.add(sectionLabel("局域网发现的节点"));
        List<Models.Peer> peers = engine.onlinePeers();
        if (peers.isEmpty()) {
            panel.add(infoLabel("暂未发现（公网互联不依赖局域网发现）。"));
        }
        for (Models.Peer peer : peers) {
            panel.add(infoLabel("🟢 " + peer.nickname + "  " + peer.email
                    + "  " + peer.host + ":" + peer.port));
        }

        panel.add(sectionLabel("手动添加节点"));
        final JTextField hostField = new JTextField();
        hostField.setBorder(fieldBorder("对方公网 IP 或域名"));
        final JTextField portField = new JTextField("39210");
        portField.setBorder(fieldBorder("节点端口"));
        final JTextField emailField = new JTextField();
        emailField.setBorder(fieldBorder("对方邮箱"));
        panel.add(hostField);
        panel.add(Box.createVerticalStrut(8));
        panel.add(portField);
        panel.add(Box.createVerticalStrut(8));
        panel.add(emailField);
        panel.add(Box.createVerticalStrut(12));
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        buttons.setBackground(Color.WHITE);
        JButton addBtn = primaryButton("添加手动节点");
        addBtn.addActionListener(new ActionListener() {
            public void actionPerformed(ActionEvent e) {
                String host = hostField.getText().trim();
                String email = emailField.getText().trim().toLowerCase();
                int port = parsePort(portField.getText(), 39210);
                if (host.length() == 0 || !MailNodeEngine.isValidEmail(email)) {
                    JOptionPane.showMessageDialog(frame, "请填对方 IP/域名和正确邮箱");
                    return;
                }
                try {
                    engine.addManualPeer(host, port);
                    engine.addContact(email, "");
                    setStatus("已添加手动节点 " + host + ":" + port);
                    refreshContacts();
                } catch (Exception ex) {
                    JOptionPane.showMessageDialog(frame, "添加失败：" + ex.getMessage());
                }
            }
        });
        buttons.add(addBtn);
        JButton refreshBtn = smallButton("刷新公网状态");
        refreshBtn.addActionListener(new ActionListener() {
            public void actionPerformed(ActionEvent e) {
                new Thread(new Runnable() {
                    public void run() {
                        engine.refreshPublicAddress();
                        SwingUtilities.invokeLater(new Runnable() {
                            public void run() { setStatus(engine.mqttStatus()); }
                        });
                    }
                }, "mailnode-stun-ui").start();
            }
        });
        buttons.add(refreshBtn);
        JButton restartBtn = smallButton("重启节点");
        restartBtn.addActionListener(new ActionListener() {
            public void actionPerformed(ActionEvent e) {
                engine.restartNodeServices();
                setStatus("节点已重启");
            }
        });
        buttons.add(restartBtn);
        JButton copyBtn = smallButton("复制名片");
        copyBtn.addActionListener(new ActionListener() {
            public void actionPerformed(ActionEvent e) {
                copyText(engine.nodeCard());
                setStatus("名片已复制");
            }
        });
        buttons.add(copyBtn);
        panel.add(buttons);

        JScrollPane scroll = new JScrollPane(panel);
        scroll.setPreferredSize(new Dimension(620, 560));
        JOptionPane.showMessageDialog(frame, scroll, "公网节点",
                JOptionPane.PLAIN_MESSAGE);
    }

    private void showSyncDialog() {
        JPanel panel = formPanel();
        panel.add(sectionLabel("🔄 Sync 多设备同步"));
        panel.add(infoLabel("同一邮箱在手机/Windows/Linux 登录，消息、联系人、已读、"
                + "昵称设置自动同步，经邮箱文件夹与加密中继传输。\n"
                + "上次同步：" + (engine.store().lastSyncAt > 0
                ? formatTime(engine.store().lastSyncAt) : "从未") + "\n"
                + "同步结果：" + engine.store().lastSyncResult + "\n"
                + "待同步记录：" + engine.store().syncPending.size()));
        final JCheckBox autoBox = new JCheckBox("自动同步", engine.store().syncEnabled);
        final JCheckBox mailBox = new JCheckBox("邮箱同步（MailNodeSync 文件夹）",
                engine.store().syncViaMail);
        final JCheckBox mqttBox = new JCheckBox("中继同步（加密）",
                engine.store().syncViaMqtt);
        for (JCheckBox box : new JCheckBox[]{autoBox, mailBox, mqttBox}) {
            box.setBackground(Color.WHITE);
            box.setAlignmentX(Component.LEFT_ALIGNMENT);
            panel.add(box);
        }
        panel.add(sectionLabel("我的设备"));
        if (engine.store().devices.isEmpty()) {
            panel.add(infoLabel("暂无设备记录，点「立即同步」后生成。"));
        }
        for (Models.Device d : engine.store().devices.values()) {
            panel.add(infoLabel((d.deviceId.equals(engine.store().deviceId)
                    ? "本机 · " : "") + d.name + "（" + d.platform + "）· 最后在线 "
                    + (d.lastSeen > 0 ? formatTime(d.lastSeen) : "-")));
        }
        panel.add(sectionLabel("冲突策略"));
        panel.add(infoLabel("消息按 id 去重；联系人/昵称/设置/已读以最后修改为准（LWW）；"
                + "与联系人节点相遇时交换消息清单补齐缺失（反熵）。"));
        panel.add(Box.createVerticalStrut(12));
        JButton syncBtn = primaryButton("保存并立即同步");
        syncBtn.addActionListener(new ActionListener() {
            public void actionPerformed(ActionEvent e) {
                engine.store().syncEnabled = autoBox.isSelected();
                engine.store().syncViaMail = mailBox.isSelected();
                engine.store().syncViaMqtt = mqttBox.isSelected();
                engine.store().save();
                setStatus("正在同步…");
                new Thread(new Runnable() {
                    public void run() {
                        final String result = engine.syncNow();
                        SwingUtilities.invokeLater(new Runnable() {
                            public void run() {
                                setStatus(result);
                                refreshContacts();
                                refreshMessages(false);
                            }
                        });
                    }
                }, "mailnode-sync-ui").start();
            }
        });
        panel.add(syncBtn);
        JScrollPane scroll = new JScrollPane(panel);
        scroll.setPreferredSize(new Dimension(560, 520));
        JOptionPane.showMessageDialog(frame, scroll, "Sync 同步",
                JOptionPane.PLAIN_MESSAGE);
    }

    private void showSettings() {
        final Models.Account account = engine.store().account;
        JPanel panel = formPanel();

        panel.add(sectionLabel("个人资料"));
        final JTextField nickField = new JTextField(account.nickname);
        nickField.setBorder(fieldBorder("昵称"));
        panel.add(nickField);
        panel.add(infoLabel(account.email + " · " + engine.mqttStatus()));

        panel.add(sectionLabel("账号与服务器"));
        panel.add(infoLabel("IMAP " + account.imapHost + ":" + account.imapPort
                + " " + account.imapSecurity + "（实际可用 "
                + (account.imapWorking.length() > 0 ? account.imapWorking : "未记录") + "）\n"
                + "SMTP " + account.smtpHost + ":" + account.smtpPort
                + " " + account.smtpSecurity + "（实际可用 "
                + (account.smtpWorking.length() > 0 ? account.smtpWorking : "未记录") + "）\n"
                + pollStatusText()));
        final JTextField imapHost = new JTextField(account.imapHost);
        imapHost.setBorder(fieldBorder("IMAP 服务器"));
        final JTextField imapPort = new JTextField(String.valueOf(account.imapPort));
        imapPort.setBorder(fieldBorder("IMAP 端口"));
        final JTextField smtpHost = new JTextField(account.smtpHost);
        smtpHost.setBorder(fieldBorder("SMTP 服务器"));
        final JTextField smtpPort = new JTextField(String.valueOf(account.smtpPort));
        smtpPort.setBorder(fieldBorder("SMTP 端口"));
        panel.add(imapHost);
        panel.add(Box.createVerticalStrut(6));
        panel.add(imapPort);
        panel.add(Box.createVerticalStrut(6));
        panel.add(smtpHost);
        panel.add(Box.createVerticalStrut(6));
        panel.add(smtpPort);

        panel.add(sectionLabel("公网节点"));
        final JCheckBox publicBox = new JCheckBox("公网节点（中继+打洞）",
                engine.store().publicNodeEnabled);
        final JCheckBox lanBox = new JCheckBox("局域网节点", engine.store().nodeEnabled);
        final JCheckBox copyBox = new JCheckBox("同时发邮箱副本（防丢）",
                engine.store().alwaysMailCopy);
        for (JCheckBox box : new JCheckBox[]{publicBox, lanBox, copyBox}) {
            box.setBackground(Color.WHITE);
            box.setAlignmentX(Component.LEFT_ALIGNMENT);
            panel.add(box);
        }
        panel.add(infoLabel("中继 broker（每行一个，host:端口:tls/plain，自建中继填你的服务器）："));
        final JTextArea brokersArea = new JTextArea(joinLines(engine.store().brokers), 4, 40);
        panel.add(new JScrollPane(brokersArea));
        panel.add(infoLabel("STUN 服务器（每行一个，host:端口）："));
        final JTextArea stunArea = new JTextArea(joinLines(engine.store().stunServers), 3, 40);
        panel.add(new JScrollPane(stunArea));
        panel.add(infoLabel("通道优先级（udp,relay,node,mail 任意顺序）："));
        final JTextField priorityField = new JTextField(engine.store().channelPriority);
        panel.add(priorityField);
        final JTextField nodePortField = new JTextField(String.valueOf(engine.store().nodePort));
        nodePortField.setBorder(fieldBorder("局域网节点端口"));
        final JTextField udpPortField = new JTextField(String.valueOf(engine.store().udpPort));
        udpPortField.setBorder(fieldBorder("UDP 打洞端口"));
        panel.add(Box.createVerticalStrut(6));
        panel.add(nodePortField);
        panel.add(Box.createVerticalStrut(6));
        panel.add(udpPortField);

        panel.add(sectionLabel("通知与后台"));
        final JCheckBox notifyBox = new JCheckBox("新消息通知", engine.store().notifyEnabled);
        notifyBox.setBackground(Color.WHITE);
        notifyBox.setAlignmentX(Component.LEFT_ALIGNMENT);
        panel.add(notifyBox);
        final JTextField pollField = new JTextField(String.valueOf(engine.store().pollSeconds));
        pollField.setBorder(fieldBorder("轮询间隔（秒）"));
        panel.add(pollField);

        panel.add(sectionLabel("存储与备份"));
        panel.add(infoLabel("消息 " + engine.store().messages.size()
                + " 条 · 联系人 " + engine.store().contacts.size()
                + " · 本地占用 " + (engine.store().storageBytes() / 1024) + " KB"));
        JPanel storageBtns = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        storageBtns.setBackground(Color.WHITE);
        JButton exportBtn = smallButton("导出备份");
        exportBtn.addActionListener(new ActionListener() {
            public void actionPerformed(ActionEvent e) { exportBackup(); }
        });
        storageBtns.add(exportBtn);
        JButton importBtn = smallButton("导入备份");
        importBtn.addActionListener(new ActionListener() {
            public void actionPerformed(ActionEvent e) { importBackup(); }
        });
        storageBtns.add(importBtn);
        JButton clearCacheBtn = smallButton("清理缓存");
        clearCacheBtn.addActionListener(new ActionListener() {
            public void actionPerformed(ActionEvent e) {
                engine.store().clearCache();
                setStatus("缓存已清理");
            }
        });
        storageBtns.add(clearCacheBtn);
        panel.add(storageBtns);

        panel.add(sectionLabel("安全"));
        panel.add(infoLabel("我的公钥指纹：" + CryptoBox.fingerprint(engine.identity().publicKeyB64)
                + "\n授权码仅保存在本机（混淆存储，非加密），请用可撤销的授权码。"));
        for (final Models.Contact c : engine.store().contacts.values()) {
            if (!c.keyPinned) continue;
            JPanel row = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
            row.setBackground(Color.WHITE);
            row.add(new JLabel("🔒 " + c.email + " " + CryptoBox.fingerprint(c.publicKey)));
            JButton reset = smallButton("重置");
            reset.addActionListener(new ActionListener() {
                public void actionPerformed(ActionEvent e) {
                    c.publicKey = "";
                    c.keyPinned = false;
                    engine.store().save();
                    setStatus("已重置 " + c.email + " 的锁定公钥");
                }
            });
            row.add(reset);
            panel.add(row);
        }

        panel.add(sectionLabel("诊断"));
        JPanel diagBtns = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 4));
        diagBtns.setBackground(Color.WHITE);
        JButton diagBtn = smallButton("连接诊断");
        diagBtn.addActionListener(new ActionListener() {
            public void actionPerformed(ActionEvent e) { runDiagnosticsAsync(false); }
        });
        diagBtns.add(diagBtn);
        JButton recvBtn = smallButton("收信专项");
        recvBtn.addActionListener(new ActionListener() {
            public void actionPerformed(ActionEvent e) { runDiagnosticsAsync(true); }
        });
        diagBtns.add(recvBtn);
        JButton selfBtn = smallButton("给自己发测试");
        selfBtn.addActionListener(new ActionListener() {
            public void actionPerformed(ActionEvent e) { runSelfTestAsync(engine.myEmail()); }
        });
        diagBtns.add(selfBtn);
        JButton dualBtn = smallButton("双账号自测");
        dualBtn.addActionListener(new ActionListener() {
            public void actionPerformed(ActionEvent e) {
                String target = JOptionPane.showInputDialog(frame, "另一个邮箱地址");
                if (target != null && MailNodeEngine.isValidEmail(target.trim())) {
                    runSelfTestAsync(target.trim().toLowerCase());
                } else if (target != null) {
                    JOptionPane.showMessageDialog(frame, "邮箱格式不正确");
                }
            }
        });
        diagBtns.add(dualBtn);
        JButton logBtn = smallButton("查看日志");
        logBtn.addActionListener(new ActionListener() {
            public void actionPerformed(ActionEvent e) {
                StringBuilder sb = new StringBuilder();
                for (String line : engine.store().logLines) sb.append(line).append('\n');
                showTextResult("运行日志", sb.length() > 0 ? sb.toString() : "暂无日志");
            }
        });
        diagBtns.add(logBtn);
        panel.add(diagBtns);

        panel.add(sectionLabel("关于"));
        panel.add(infoLabel("邮聊 MailNode " + MailNodeEngine.VERSION
                + " · SMTP/IMAP + MQTT 中继 + UDP 打洞 + 节点直连 · MIT 开源"));
        JPanel aboutBtns = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        aboutBtns.setBackground(Color.WHITE);
        JButton updateBtn = smallButton("检查更新");
        updateBtn.addActionListener(new ActionListener() {
            public void actionPerformed(ActionEvent e) {
                openUrl("https://github.com/fly024089-sketch/mailnode-chat/releases");
            }
        });
        aboutBtns.add(updateBtn);
        JButton repoBtn = smallButton("开源地址");
        repoBtn.addActionListener(new ActionListener() {
            public void actionPerformed(ActionEvent e) {
                openUrl("https://github.com/fly024089-sketch/mailnode-chat");
            }
        });
        aboutBtns.add(repoBtn);
        panel.add(aboutBtns);

        panel.add(Box.createVerticalStrut(16));
        JPanel bottom = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        bottom.setBackground(Color.WHITE);
        JButton saveBtn = primaryButton("保存设置");
        saveBtn.addActionListener(new ActionListener() {
            public void actionPerformed(ActionEvent e) {
                Models.Account a = engine.store().account;
                if (nickField.getText().trim().length() > 0) {
                    a.nickname = nickField.getText().trim();
                }
                a.imapHost = imapHost.getText().trim();
                a.smtpHost = smtpHost.getText().trim();
                a.imapPort = parsePort(imapPort.getText(), a.imapPort);
                a.smtpPort = parsePort(smtpPort.getText(), a.smtpPort);
                a.imapSecurity = a.imapPort == 143 ? Models.SEC_STARTTLS : Models.SEC_SSL;
                a.smtpSecurity = a.smtpPort == 587 ? Models.SEC_STARTTLS : Models.SEC_SSL;
                engine.store().publicNodeEnabled = publicBox.isSelected();
                engine.store().nodeEnabled = lanBox.isSelected();
                engine.store().alwaysMailCopy = copyBox.isSelected();
                engine.store().notifyEnabled = notifyBox.isSelected();
                engine.store().brokers.clear();
                engine.store().brokers.addAll(splitLines(brokersArea.getText()));
                engine.store().stunServers.clear();
                engine.store().stunServers.addAll(splitLines(stunArea.getText()));
                if (priorityField.getText().trim().length() > 0) {
                    engine.store().channelPriority = priorityField.getText().trim();
                }
                engine.store().nodePort = parsePort(nodePortField.getText(),
                        engine.store().nodePort);
                engine.store().udpPort = parsePort(udpPortField.getText(),
                        engine.store().udpPort);
                engine.store().pollSeconds = Math.max(15,
                        parsePort(pollField.getText(), engine.store().pollSeconds));
                engine.store().save();
                engine.recordProfileChanged();
                engine.recordSettingsChanged();
                engine.restartNodeServices();
                startPolling();
                setStatus("设置已保存");
                showMain();
            }
        });
        bottom.add(saveBtn);
        JButton verifyBtn = smallButton("重新验证登录");
        verifyBtn.addActionListener(new ActionListener() {
            public void actionPerformed(ActionEvent e) {
                new Thread(new Runnable() {
                    public void run() {
                        final MailNodeEngine.LoginResult r =
                                engine.testLogin(engine.store().account.copy());
                        SwingUtilities.invokeLater(new Runnable() {
                            public void run() {
                                JOptionPane.showMessageDialog(frame,
                                        r.ok ? "登录验证成功" : "验证失败：" + r.error);
                            }
                        });
                    }
                }, "mailnode-verify").start();
            }
        });
        bottom.add(verifyBtn);
        JButton logoutBtn = smallButton("退出登录");
        logoutBtn.setForeground(new Color(0xC0, 0x39, 0x2B));
        logoutBtn.addActionListener(new ActionListener() {
            public void actionPerformed(ActionEvent e) {
                int choice = JOptionPane.showConfirmDialog(frame,
                        "本地消息与联系人保留，重新登录同一邮箱即可继续。确定退出？",
                        "退出登录", JOptionPane.YES_NO_OPTION);
                if (choice == JOptionPane.YES_OPTION) {
                    engine.logout(false);
                    currentPeer = "";
                    showLogin();
                }
            }
        });
        bottom.add(logoutBtn);
        JButton wipeBtn = smallButton("清空全部数据");
        wipeBtn.setForeground(new Color(0xC0, 0x39, 0x2B));
        wipeBtn.addActionListener(new ActionListener() {
            public void actionPerformed(ActionEvent e) {
                int choice = JOptionPane.showConfirmDialog(frame,
                        "消息、联系人、密钥都会删除且不可恢复，确定？",
                        "清空全部数据", JOptionPane.YES_NO_OPTION);
                if (choice == JOptionPane.YES_OPTION) {
                    engine.logout(true);
                    currentPeer = "";
                    showLogin();
                }
            }
        });
        bottom.add(wipeBtn);
        panel.add(bottom);

        JScrollPane scroll = new JScrollPane(panel);
        scroll.setPreferredSize(new Dimension(640, 640));
        scroll.getVerticalScrollBar().setUnitIncrement(16);
        JOptionPane.showMessageDialog(frame, scroll, "设置", JOptionPane.PLAIN_MESSAGE);
    }

    private static String joinLines(List<String> list) {
        StringBuilder sb = new StringBuilder();
        for (String item : list) sb.append(item).append('\n');
        return sb.toString();
    }

    private static List<String> splitLines(String text) {
        List<String> out = new java.util.ArrayList<String>();
        for (String line : text.split("\n")) {
            String value = line.trim();
            if (value.length() > 0) out.add(value);
        }
        return out;
    }

    private void copyText(String text) {
        try {
            java.awt.Toolkit.getDefaultToolkit().getSystemClipboard()
                    .setContents(new java.awt.datatransfer.StringSelection(text), null);
        } catch (Exception ignored) { }
    }

    private void openUrl(String url) {
        try {
            java.awt.Desktop.getDesktop().browse(new java.net.URI(url));
        } catch (Exception e) {
            copyText(url);
            JOptionPane.showMessageDialog(frame, "无法打开浏览器，链接已复制：\n" + url);
        }
    }

    private void exportBackup() {
        JFileChooser chooser = new JFileChooser();
        chooser.setSelectedFile(new File("mailnode-backup.json"));
        if (chooser.showSaveDialog(frame) != JFileChooser.APPROVE_OPTION) return;
        try {
            java.nio.file.Files.write(chooser.getSelectedFile().toPath(),
                    engine.store().exportBackup().getBytes("UTF-8"));
            setStatus("备份已导出（不含授权码与私钥）");
        } catch (Exception e) {
            JOptionPane.showMessageDialog(frame, "导出失败：" + e.getMessage());
        }
    }

    private void importBackup() {
        JFileChooser chooser = new JFileChooser();
        if (chooser.showOpenDialog(frame) != JFileChooser.APPROVE_OPTION) return;
        try {
            String json = new String(java.nio.file.Files.readAllBytes(
                    chooser.getSelectedFile().toPath()), "UTF-8");
            String result = engine.store().importBackup(json);
            setStatus("导入完成：" + result);
            refreshContacts();
            refreshMessages(false);
        } catch (Exception e) {
            JOptionPane.showMessageDialog(frame, "导入失败：" + e.getMessage());
        }
    }

    // ---------------- helpers ----------------

    static String formatTime(long ts) {
        Date d = new Date(ts);
        Date now = new Date();
        SimpleDateFormat day = new SimpleDateFormat("yyyy-MM-dd");
        if (day.format(d).equals(day.format(now))) {
            return new SimpleDateFormat("HH:mm").format(d);
        }
        return new SimpleDateFormat("MM-dd HH:mm").format(d);
    }

    static String escape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    static int parsePort(String s, int def) {
        try {
            int v = Integer.parseInt(s.trim());
            return v > 0 && v < 65536 ? v : def;
        } catch (Exception e) {
            return def;
        }
    }

    static String join(List<String> list, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(list.get(i));
        }
        return sb.toString();
    }

    static JLabel label(String text) {
        JLabel l = new JLabel(text);
        l.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 13));
        l.setForeground(TEXT);
        l.setAlignmentX(Component.LEFT_ALIGNMENT);
        l.setBorder(BorderFactory.createEmptyBorder(0, 0, 4, 0));
        return l;
    }

    static javax.swing.border.Border fieldBorder(String title) {
        return BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(BORDER),
                BorderFactory.createEmptyBorder(8, 10, 8, 10));
    }

    static JTextField textField(String placeholder) {
        JTextField f = new JTextField();
        f.setBorder(fieldBorder(placeholder));
        f.setToolTipText(placeholder);
        f.setMaximumSize(new Dimension(Integer.MAX_VALUE, 42));
        f.setAlignmentX(Component.LEFT_ALIGNMENT);
        f.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 15));
        return f;
    }

    static JPanel row(Component... comps) {
        JPanel p = new JPanel(new java.awt.GridLayout(1, comps.length, 8, 0));
        p.setBackground(Color.WHITE);
        p.setAlignmentX(Component.LEFT_ALIGNMENT);
        p.setMaximumSize(new Dimension(Integer.MAX_VALUE, 42));
        for (Component c : comps) p.add(c);
        return p;
    }

    static JButton primaryButton(String text) {
        JButton b = new JButton(text);
        b.setBackground(ACCENT);
        b.setForeground(Color.WHITE);
        b.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 15));
        b.setFocusPainted(false);
        b.setBorder(BorderFactory.createEmptyBorder(10, 18, 10, 18));
        b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        return b;
    }

    static JButton smallButton(String text) {
        JButton b = new JButton(text);
        b.setBackground(new Color(0xEE, 0xF3, 0xF7));
        b.setForeground(ACCENT_DARK);
        b.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 13));
        b.setFocusPainted(false);
        b.setBorder(BorderFactory.createEmptyBorder(7, 12, 7, 12));
        b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        return b;
    }

    static Color avatarColor(String name) {
        int h = name == null ? 0 : Math.abs(name.hashCode());
        return AVATAR_COLORS[h % AVATAR_COLORS.length];
    }

    static class Avatar extends JPanel {
        private final String initial;
        private final Color color;
        private final int size;

        Avatar(String name, int size) {
            this.size = size;
            String n = name == null || name.length() == 0 ? "?" : name.trim();
            this.initial = n.substring(0, 1).toUpperCase();
            this.color = avatarColor(n);
            setPreferredSize(new Dimension(size, size));
            setMinimumSize(new Dimension(size, size));
            setMaximumSize(new Dimension(size, size));
            setOpaque(false);
        }

        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING,
                    RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(color);
            g2.fillOval(0, 0, size - 1, size - 1);
            g2.setColor(Color.WHITE);
            g2.setFont(new Font(Font.SANS_SERIF, Font.BOLD, size * 42 / 100));
            java.awt.FontMetrics fm = g2.getFontMetrics();
            int x = (size - fm.stringWidth(initial)) / 2;
            int y = (size - fm.getHeight()) / 2 + fm.getAscent();
            g2.drawString(initial, x, y);
            g2.dispose();
        }
    }
}
