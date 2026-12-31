package com.hhhj.mailnode.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.text.InputType;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.hhhj.mailnode.core.CryptoBox;
import com.hhhj.mailnode.core.Diagnostics;
import com.hhhj.mailnode.core.Discovery;
import com.hhhj.mailnode.core.MailNodeEngine;
import com.hhhj.mailnode.core.Models;
import com.hhhj.mailnode.core.ProviderPresets;

import java.util.ArrayList;
import java.util.List;

/**
 * 邮聊 MailNode Android UI (programmatic, Telegram/Messenger style).
 * Screens: login -> tabs (chats / node / settings) -> chat.
 */
public class MainActivity extends Activity {
    private App app;
    private MailNodeEngine engine;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private String currentTab = "chats"; // chats | node | settings
    private String currentPeer = "";     // non-empty = chat screen open
    private String searchQuery = "";
    private String statusText = "";

    private LinearLayout contentArea;
    private LinearLayout messagesBox;
    private ScrollView messagesScroll;
    private EditText inputField;
    private Runnable pollRunnable;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        app = (App) getApplication();
        engine = app.engine();
        app.uiRefresh = new Runnable() {
            public void run() {
                handler.post(new Runnable() {
                    public void run() { refreshDynamic(); }
                });
            }
        };
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
        }
        if (engine.isLoggedIn()) {
            showMain();
            startPollServiceIfEnabled();
            pollNow();
        } else {
            showLogin();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        app.activityVisible = true;
        if (engine.isLoggedIn()) {
            engine.startNodeServices();
            engine.announceNow();
            pollNow();
        }
    }

    @Override
    protected void onPause() {
        app.activityVisible = false;
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        app.uiRefresh = null;
        if (pollRunnable != null) handler.removeCallbacks(pollRunnable);
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (currentPeer.length() > 0) {
            currentPeer = "";
            showMain();
        } else {
            super.onBackPressed();
        }
    }

    private void startPollServiceIfEnabled() {
        if (engine.isLoggedIn() && engine.store().backgroundNotify) {
            Intent intent = new Intent(this, PollService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent);
            } else {
                startService(intent);
            }
        }
    }

    private void stopPollService() {
        stopService(new Intent(this, PollService.class));
    }

    private void pollNow() {
        if (!engine.isLoggedIn()) return;
        statusText = "正在收取邮件…";
        refreshStatusOnly();
        new Thread(new Runnable() {
            public void run() {
                try {
                    final int added = engine.pollInbox();
                    handler.post(new Runnable() {
                        public void run() {
                            String err = engine.store().lastPollError;
                            statusText = err.length() > 0 ? "收信失败：" + err
                                    : added > 0 ? "收到 " + added + " 条新消息" : "已同步";
                            refreshDynamic();
                        }
                    });
                } catch (final Exception e) {
                    handler.post(new Runnable() {
                        public void run() {
                            statusText = "收信失败：" + e.getMessage();
                            refreshDynamic();
                        }
                    });
                }
            }
        }).start();
        scheduleNextPoll();
    }

    private void scheduleNextPoll() {
        if (pollRunnable != null) handler.removeCallbacks(pollRunnable);
        int seconds = Math.max(15, engine.store().pollSeconds);
        pollRunnable = new Runnable() {
            public void run() {
                if (app.activityVisible) pollNow();
                else scheduleNextPoll();
            }
        };
        handler.postDelayed(pollRunnable, seconds * 1000L);
    }

    private void refreshStatusOnly() {
        // Status is rendered inside tab headers; a full dynamic refresh is cheap.
        refreshDynamic();
    }

    /** Rebuild the visible list area without losing input focus/text. */
    private void refreshDynamic() {
        if (contentArea == null) return;
        if (currentPeer.length() > 0) {
            buildMessages();
        } else {
            buildTabContent();
        }
    }

    // ---------------- login ----------------

    private void showLogin() {
        contentArea = null;
        messagesBox = null;
        currentPeer = "";
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Ui.BG);
        LinearLayout root = Ui.column(this);
        root.setPadding(Ui.dp(this, 28), Ui.dp(this, 48), Ui.dp(this, 28), Ui.dp(this, 32));
        scroll.addView(root);

        TextView logo = Ui.text(this, "✉", 44, Color.WHITE, true);
        logo.setGravity(Gravity.CENTER);
        logo.setBackground(Ui.rounded(Ui.ACCENT, 22, this));
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(
                Ui.dp(this, 84), Ui.dp(this, 84));
        logoLp.gravity = Gravity.CENTER_HORIZONTAL;
        logo.setLayoutParams(logoLp);
        root.addView(logo);
        root.addView(Ui.spacer(this, 16));

        TextView title = Ui.text(this, "邮聊 MailNode", 30, Ui.ACCENT, true);
        title.setGravity(Gravity.CENTER);
        root.addView(title);
        TextView sub = Ui.text(this, "用你自己的邮箱聊天 · 没有中心服务器\n装上软件，你就是一个节点",
                15, Ui.MUTED, false);
        sub.setGravity(Gravity.CENTER);
        root.addView(sub);
        root.addView(Ui.spacer(this, 28));

        root.addView(Ui.text(this, "邮箱", 14, Ui.TEXT, true));
        root.addView(Ui.spacer(this, 6));
        final EditText emailField = Ui.field(this, "邮箱地址，如 you@qq.com", false);
        emailField.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        root.addView(emailField);
        root.addView(Ui.spacer(this, 14));

        root.addView(Ui.text(this, "昵称（选填）", 14, Ui.TEXT, true));
        root.addView(Ui.spacer(this, 6));
        final EditText nickField = Ui.field(this, "别人看到的名字", false);
        root.addView(nickField);
        root.addView(Ui.spacer(this, 14));

        root.addView(Ui.text(this, "授权码 / 应用专用密码", 14, Ui.TEXT, true));
        root.addView(Ui.spacer(this, 6));
        final EditText passField = Ui.field(this, "不是邮箱登录密码", true);
        root.addView(passField);
        root.addView(Ui.spacer(this, 10));

        final TextView hint = Ui.text(this,
                "没有官方服务器，所以没有验证码登录：请填邮箱的授权码/应用专用密码。\n"
                        + "QQ邮箱：电脑打开 mail.qq.com → 设置 → 账户 → 开启「IMAP/SMTP服务」"
                        + "→ 生成 16 位授权码填到下面（不是 QQ 密码）。",
                13, 0xFFB06A00, false);
        root.addView(hint);
        root.addView(Ui.spacer(this, 14));

        final LinearLayout advanced = Ui.column(this);
        advanced.setVisibility(View.GONE);
        advanced.addView(Ui.text(this, "IMAP 服务器 / 端口", 14, Ui.TEXT, true));
        advanced.addView(Ui.spacer(this, 6));
        LinearLayout imapRow = Ui.row(this);
        final EditText imapHost = Ui.field(this, "imap.qq.com", false);
        imapHost.setLayoutParams(Ui.weight(2));
        final EditText imapPort = Ui.field(this, "993", false);
        imapPort.setLayoutParams(Ui.weight(1));
        imapRow.addView(imapHost);
        imapRow.addView(imapPort);
        advanced.addView(imapRow);
        advanced.addView(Ui.spacer(this, 10));
        advanced.addView(Ui.text(this, "SMTP 服务器 / 端口", 14, Ui.TEXT, true));
        advanced.addView(Ui.spacer(this, 6));
        LinearLayout smtpRow = Ui.row(this);
        final EditText smtpHost = Ui.field(this, "smtp.qq.com", false);
        smtpHost.setLayoutParams(Ui.weight(2));
        final EditText smtpPort = Ui.field(this, "465", false);
        smtpPort.setLayoutParams(Ui.weight(1));
        smtpRow.addView(smtpHost);
        smtpRow.addView(smtpPort);
        advanced.addView(smtpRow);
        advanced.addView(Ui.spacer(this, 6));
        advanced.addView(Ui.text(this, "加密方式：IMAP 993 与 SMTP 465 用 SSL，SMTP 587 用 STARTTLS（按端口自动判断）",
                12, Ui.MUTED, false));
        root.addView(advanced);

        final Switch advToggle = new Switch(this);
        advToggle.setText("高级设置（手动填写服务器）");
        advToggle.setTextSize(15);
        advToggle.setMinHeight(Ui.dp(this, 48));
        advToggle.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(android.widget.CompoundButton b, boolean checked) {
                advanced.setVisibility(checked ? View.VISIBLE : View.GONE);
            }
        });
        root.addView(advToggle);
        root.addView(Ui.spacer(this, 12));

        final TextView error = Ui.text(this, "", 14, Ui.RED, false);
        root.addView(error);
        root.addView(Ui.spacer(this, 8));

        final Button loginBtn = Ui.primaryButton(this, "登录（验证邮箱）");
        root.addView(loginBtn);
        root.addView(Ui.spacer(this, 16));
        root.addView(Ui.text(this,
                "登录会真实连接你的邮箱服务商验证 IMAP 收信与 SMTP 发信。"
                        + "授权码只保存在本机（混淆存储，非加密），建议使用可撤销的授权码。",
                12, Ui.MUTED, false));

        emailField.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(Editable s) {
                String email = s.toString().trim();
                if (email.contains("@")) {
                    Models.Account probeWarn = new Models.Account();
                    probeWarn.email = email;
                    probeWarn.password = passField.getText().toString();
                    String warn = MailNodeEngine.credentialWarning(probeWarn);
                    hint.setText(ProviderPresets.hintFor(email)
                            + (warn.length() > 0 ? "\n" + warn : ""));
                    Models.Account probe = new Models.Account();
                    probe.email = email;
                    ProviderPresets.applyTo(probe);
                    imapHost.setText(probe.imapHost);
                    imapPort.setText(String.valueOf(probe.imapPort));
                    smtpHost.setText(probe.smtpHost);
                    smtpPort.setText(String.valueOf(probe.smtpPort));
                }
            }
        });

        loginBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                final String email = emailField.getText().toString().trim().toLowerCase();
                final String password = passField.getText().toString();
                if (!email.contains("@") || password.length() == 0) {
                    error.setText("请填写邮箱和授权码/应用专用密码");
                    return;
                }
                final Models.Account account = new Models.Account();
                account.email = email;
                account.nickname = nickField.getText().toString().trim();
                account.password = password;
                ProviderPresets.applyTo(account);
                if (advToggle.isChecked()) {
                    account.imapHost = imapHost.getText().toString().trim();
                    account.imapPort = parsePort(imapPort.getText().toString(), 993);
                    account.imapSecurity = account.imapPort == 143
                            ? Models.SEC_STARTTLS : Models.SEC_SSL;
                    account.smtpHost = smtpHost.getText().toString().trim();
                    account.smtpPort = parsePort(smtpPort.getText().toString(), 465);
                    account.smtpSecurity = account.smtpPort == 587
                            ? Models.SEC_STARTTLS : Models.SEC_SSL;
                }
                loginBtn.setEnabled(false);
                loginBtn.setText("正在验证邮箱…");
                error.setText("");
                new Thread(new Runnable() {
                    public void run() {
                        final MailNodeEngine.LoginResult result = engine.testLogin(account);
                        handler.post(new Runnable() {
                            public void run() {
                                loginBtn.setEnabled(true);
                                loginBtn.setText("登录（验证邮箱）");
                                if (result.ok) {
                                    app.acquireMulticastLock();
                                    engine.completeLogin(account);
                                    showMain();
                                    startPollServiceIfEnabled();
                                    pollNow();
                                } else {
                                    error.setText(result.error
                                            + (result.warning.length() > 0
                                            ? "\n" + result.warning : ""));
                                }
                            }
                        });
                    }
                }).start();
            }
        });

        setContentView(scroll);
    }

    // ---------------- main shell ----------------

    private void showMain() {
        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(Ui.BG);

        if (currentPeer.length() > 0) {
            root.addView(buildChatHeader());
            messagesScroll = new ScrollView(this);
            messagesScroll.setBackgroundColor(Ui.CHAT_BG);
            messagesScroll.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
            messagesBox = Ui.column(this);
            messagesBox.setPadding(Ui.dp(this, 12), Ui.dp(this, 12),
                    Ui.dp(this, 12), Ui.dp(this, 12));
            messagesScroll.addView(messagesBox);
            root.addView(messagesScroll);
            root.addView(buildInputBar());
            contentArea = null;
            setContentView(root);
            buildMessages();
            return;
        }

        root.addView(buildTopBar());
        contentArea = Ui.column(this);
        contentArea.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        root.addView(contentArea);
        root.addView(buildBottomNav());
        messagesBox = null;
        setContentView(root);
        buildTabContent();
    }

    private View buildTopBar() {
        LinearLayout bar = Ui.row(this);
        bar.setBackgroundColor(Color.WHITE);
        bar.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 12), Ui.dp(this, 12));
        LinearLayout texts = Ui.column(this);
        texts.setLayoutParams(Ui.weight(1));
        String title = "chats".equals(currentTab) ? "邮聊"
                : "node".equals(currentTab) ? "公网节点"
                : "sync".equals(currentTab) ? "Sync 同步" : "设置";
        texts.addView(Ui.text(this, title, 21, Ui.TEXT, true));
        String sub = statusText.length() > 0 ? statusText
                : engine.myEmail() + (engine.isNodeRunning()
                ? " · 节点 :" + engine.nodePort() : "");
        texts.addView(Ui.text(this, sub, 12, Ui.MUTED, false));
        bar.addView(texts);
        Button refresh = Ui.smallButton(this, "⟳ 刷新");
        refresh.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { pollNow(); }
        });
        bar.addView(refresh);
        return bar;
    }

    private View buildBottomNav() {
        LinearLayout nav = Ui.row(this);
        nav.setBackgroundColor(Color.WHITE);
        nav.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 8));
        nav.addView(navItem("chats", "💬", "会话"));
        nav.addView(navItem("node", "🌐", "节点"));
        nav.addView(navItem("sync", "🔄", "Sync"));
        nav.addView(navItem("settings", "⚙", "设置"));
        return nav;
    }

    private View navItem(final String tab, String icon, String label) {
        LinearLayout item = Ui.column(this);
        item.setGravity(Gravity.CENTER);
        item.setLayoutParams(Ui.weight(1));
        item.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 2));
        boolean selected = tab.equals(currentTab);
        TextView iconView = Ui.text(this, icon, 20, selected ? Ui.ACCENT : Ui.MUTED, false);
        iconView.setGravity(Gravity.CENTER);
        TextView labelView = Ui.text(this, label, 12, selected ? Ui.ACCENT : Ui.MUTED, selected);
        labelView.setGravity(Gravity.CENTER);
        item.addView(iconView);
        item.addView(labelView);
        item.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                currentTab = tab;
                showMain();
            }
        });
        return item;
    }

    private void buildTabContent() {
        if (contentArea == null) return;
        contentArea.removeAllViews();
        if ("chats".equals(currentTab)) buildChatsTab();
        else if ("node".equals(currentTab)) buildNodeTab();
        else if ("sync".equals(currentTab)) buildSyncTab();
        else buildSettingsTab();
    }

    // ---------------- chats tab ----------------

    private void buildChatsTab() {
        // Receive status banner: last poll time / error + retry.
        LinearLayout banner = Ui.row(this);
        banner.setBackgroundColor(engine.store().lastPollError.length() > 0
                ? 0xFFFDECEA : 0xFFEAF4EC);
        banner.setPadding(Ui.dp(this, 14), Ui.dp(this, 8), Ui.dp(this, 10), Ui.dp(this, 8));
        TextView bannerText = Ui.text(this, pollStatusText(), 12,
                engine.store().lastPollError.length() > 0 ? Ui.RED : Ui.GREEN, false);
        bannerText.setLayoutParams(Ui.weight(1));
        banner.addView(bannerText);
        Button retryPoll = Ui.smallButton(this, "立即收信");
        retryPoll.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { pollNow(); }
        });
        banner.addView(retryPoll);
        contentArea.addView(banner);

        LinearLayout searchWrap = Ui.column(this);
        searchWrap.setBackgroundColor(Color.WHITE);
        searchWrap.setPadding(Ui.dp(this, 14), Ui.dp(this, 4), Ui.dp(this, 14), Ui.dp(this, 10));
        EditText search = Ui.field(this, "搜索联系人", false);
        search.setText(searchQuery);
        search.setSelection(searchQuery.length());
        search.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(Editable s) {
                String q = s.toString().trim().toLowerCase();
                if (!q.equals(searchQuery)) {
                    searchQuery = q;
                    buildChatsListOnly();
                }
            }
        });
        searchWrap.addView(search);
        contentArea.addView(searchWrap);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.WHITE);
        scroll.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        LinearLayout list = Ui.column(this);
        list.setTag("chatsList");
        scroll.addView(list);
        contentArea.addView(scroll);
        fillChatsList(list);

        LinearLayout bottom = Ui.row(this);
        bottom.setBackgroundColor(Color.WHITE);
        bottom.setPadding(Ui.dp(this, 16), Ui.dp(this, 10), Ui.dp(this, 16), Ui.dp(this, 12));
        Button add = Ui.primaryButton(this, "＋ 添加联系人（对方邮箱）");
        add.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { showAddContact(); }
        });
        bottom.addView(add);
        contentArea.addView(bottom);
    }

    private void buildChatsListOnly() {
        if (contentArea == null || !"chats".equals(currentTab)) return;
        View list = contentArea.findViewWithTag("chatsList");
        if (list instanceof LinearLayout) fillChatsList((LinearLayout) list);
    }

    private void fillChatsList(LinearLayout list) {
        list.removeAllViews();
        List<Models.Contact> contacts = engine.store().sortedContacts();
        int shown = 0;
        for (Models.Contact c : contacts) {
            if (searchQuery.length() > 0
                    && !c.email.toLowerCase().contains(searchQuery)
                    && !c.displayName().toLowerCase().contains(searchQuery)) continue;
            shown++;
            list.addView(contactRow(c));
            View divider = new View(this);
            divider.setBackgroundColor(Ui.BORDER);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 1);
            dlp.leftMargin = Ui.dp(this, 78);
            divider.setLayoutParams(dlp);
            list.addView(divider);
        }
        if (shown == 0) {
            TextView empty = Ui.text(this,
                    "暂无联系人\n点下方按钮，用对方邮箱添加\n对方也装邮聊即可互相聊天",
                    15, Ui.MUTED, false);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(Ui.dp(this, 24), Ui.dp(this, 64), Ui.dp(this, 24), Ui.dp(this, 24));
            list.addView(empty);
        }
    }

    private View contactRow(final Models.Contact c) {
        LinearLayout row = Ui.row(this);
        row.setPadding(Ui.dp(this, 16), Ui.dp(this, 11), Ui.dp(this, 16), Ui.dp(this, 11));
        row.setMinimumHeight(Ui.dp(this, 72));
        row.addView(new Ui.AvatarView(this, c.displayName(), 52));

        LinearLayout texts = Ui.column(this);
        texts.setLayoutParams(Ui.weight(1));
        texts.setPadding(Ui.dp(this, 13), 0, Ui.dp(this, 8), 0);
        LinearLayout nameLine = Ui.row(this);
        boolean online = engine.isPeerOnline(c.email);
        TextView name = Ui.text(this, c.displayName() + (online ? "  ●" : ""), 17,
                online ? Ui.GREEN : Ui.TEXT, true);
        name.setLayoutParams(Ui.weight(1));
        name.setSingleLine(true);
        nameLine.addView(name);
        Models.Message last = engine.store().lastMessageFor(c.email);
        nameLine.addView(Ui.text(this, last == null ? "" : Ui.formatTime(last.timestamp),
                12, Ui.MUTED, false));
        texts.addView(nameLine);
        String preview = last == null
                ? c.email + " · " + engine.channelStatus(c.email)
                : (last.outgoing ? "我: " : "") + last.body.replace('\n', ' ');
        TextView previewView = Ui.text(this, preview, 14, Ui.MUTED, false);
        previewView.setSingleLine(true);
        previewView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        texts.addView(previewView);
        row.addView(texts);

        int unread = engine.store().unreadFor(c.email);
        if (unread > 0) {
            TextView badge = Ui.text(this, String.valueOf(unread), 12, Color.WHITE, true);
            badge.setGravity(Gravity.CENTER);
            badge.setBackground(Ui.rounded(0xFF5DC86A, 11, this));
            badge.setMinWidth(Ui.dp(this, 22));
            badge.setMinHeight(Ui.dp(this, 22));
            badge.setPadding(Ui.dp(this, 6), 0, Ui.dp(this, 6), 0);
            row.addView(badge);
        }
        row.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                currentPeer = c.email;
                engine.store().markRead(c.email);
                showMain();
            }
        });
        return row;
    }

    private void showAddContact() {
        LinearLayout form = Ui.column(this);
        form.setPadding(Ui.dp(this, 20), Ui.dp(this, 8), Ui.dp(this, 20), 0);
        final EditText email = Ui.field(this, "对方邮箱，如 friend@163.com", false);
        email.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        final EditText nick = Ui.field(this, "昵称（选填）", false);
        form.addView(email);
        form.addView(Ui.spacer(this, 10));
        form.addView(nick);
        new AlertDialog.Builder(this)
                .setTitle("添加联系人")
                .setView(form)
                .setPositiveButton("添加", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface dialog, int which) {
                        final String e = email.getText().toString().trim().toLowerCase();
                        final String n = nick.getText().toString().trim();
                        if (!MailNodeEngine.isValidEmail(e)) {
                            toast("邮箱格式不正确，请核对完整地址");
                            return;
                        }
                        if (e.equals(engine.myEmail())) {
                            toast("不能添加自己（自测请用诊断里的双账号自测）");
                            return;
                        }
                        new AlertDialog.Builder(MainActivity.this)
                                .setTitle("确认联系人邮箱")
                                .setMessage("对方完整邮箱：\n" + e
                                        + "\n\n请逐字核对，填错将收不到消息。")
                                .setPositiveButton("确认添加", new DialogInterface.OnClickListener() {
                                    public void onClick(DialogInterface d, int w) {
                                        engine.addContact(e, n);
                                        currentPeer = e;
                                        showMain();
                                        pollNow();
                                    }
                                })
                                .setNegativeButton("返回修改", null)
                                .show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }
    // ---------------- chat screen ----------------

    private View buildChatHeader() {
        LinearLayout bar = Ui.row(this);
        bar.setBackgroundColor(Color.WHITE);
        bar.setPadding(Ui.dp(this, 8), Ui.dp(this, 10), Ui.dp(this, 16), Ui.dp(this, 10));
        TextView back = Ui.text(this, "‹", 30, Ui.ACCENT, false);
        back.setGravity(Gravity.CENTER);
        back.setMinWidth(Ui.dp(this, 44));
        back.setMinHeight(Ui.dp(this, 48));
        back.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                currentPeer = "";
                showMain();
            }
        });
        bar.addView(back);
        Models.Contact c = engine.store().contacts.get(currentPeer);
        String display = c == null ? currentPeer : c.displayName();
        bar.addView(new Ui.AvatarView(this, display, 42));
        LinearLayout texts = Ui.column(this);
        texts.setLayoutParams(Ui.weight(1));
        texts.setPadding(Ui.dp(this, 11), 0, 0, 0);
        TextView name = Ui.text(this, display, 17, Ui.TEXT, true);
        name.setSingleLine(true);
        texts.addView(name);
        texts.addView(Ui.text(this, currentPeer + "\n" + engine.channelStatus(currentPeer)
                + (c != null && c.keyPinned ? " · 已锁定公钥" : ""), 12, Ui.MUTED, false));
        bar.addView(texts);
        return bar;
    }

    private void buildMessages() {
        if (messagesBox == null) return;
        messagesBox.removeAllViews();
        List<Models.Message> msgs = engine.store().messagesFor(currentPeer);
        if (msgs.isEmpty()) {
            TextView empty = Ui.text(this, "还没有消息，发第一条吧\n对方装了邮聊就能收到",
                    15, Ui.MUTED, false);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(Ui.dp(this, 24), Ui.dp(this, 64), Ui.dp(this, 24), Ui.dp(this, 24));
            messagesBox.addView(empty);
        }
        for (Models.Message m : msgs) {
            messagesBox.addView(bubbleRow(m));
            messagesBox.addView(Ui.spacer(this, 8));
        }
        if (messagesScroll != null) {
            messagesScroll.post(new Runnable() {
                public void run() {
                    messagesScroll.fullScroll(View.FOCUS_DOWN);
                }
            });
        }
    }

    private View bubbleRow(final Models.Message m) {
        LinearLayout row = Ui.row(this);
        row.setGravity(m.outgoing ? Gravity.END : Gravity.START);
        if (!m.outgoing) {
            Models.Contact c = engine.store().contacts.get(m.peerEmail);
            row.addView(new Ui.AvatarView(this,
                    c == null ? m.peerEmail : c.displayName(), 34));
            View gap = new View(this);
            gap.setLayoutParams(new LinearLayout.LayoutParams(Ui.dp(this, 8), 1));
            row.addView(gap);
        }
        LinearLayout bubble = Ui.column(this);
        int maxWidth = (int) (getResources().getDisplayMetrics().widthPixels * 0.74);
        bubble.setBackground(Ui.roundedStroke(
                m.outgoing ? Ui.MINE_BUBBLE : Color.WHITE,
                m.outgoing ? 0xFFD3E8C0 : Ui.BORDER, 14, this));
        bubble.setPadding(Ui.dp(this, 13), Ui.dp(this, 9), Ui.dp(this, 13), Ui.dp(this, 7));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bubble.setLayoutParams(blp);

        TextView body = Ui.text(this, m.body, 16, Ui.TEXT, false);
        body.setMaxWidth(maxWidth);
        bubble.addView(body);

        String meta = Ui.formatTime(m.timestamp);
        if (m.outgoing) {
            if (Models.Message.STATUS_SENDING.equals(m.status)) meta += " · 发送中…";
            else if (Models.Message.STATUS_SENT.equals(m.status)) {
                meta += " · 已发送（" + Models.viaLabel(m.via) + "）";
            } else if (Models.Message.STATUS_FAILED.equals(m.status)) {
                meta += " · 发送失败（点按看详情）";
                if (m.nextRetryAt > System.currentTimeMillis()) {
                    meta += " · 将自动重试";
                }
            }
        } else {
            meta += " · " + Models.viaLabel(m.via);
        }
        if (!m.verified) meta += " · ⚠ 未验证签名";
        TextView metaView = Ui.text(this, meta, 11, Ui.MUTED, false);
        metaView.setGravity(m.outgoing ? Gravity.END : Gravity.START);
        bubble.addView(metaView);

        if (!m.verified && m.verifyNote != null && m.verifyNote.length() > 0) {
            bubble.addView(Ui.text(this, "⚠ " + m.verifyNote, 11, 0xFFB06A00, false));
        }
        bubble.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                String detail = "消息 id: " + m.id + "\n通道: " + Models.viaLabel(m.via)
                        + "\n状态: " + m.status
                        + (m.error != null && m.error.length() > 0
                        ? "\n错误详情:\n" + m.error : "")
                        + (!m.verified ? "\n验证: " + m.verifyNote : "\n验证: 签名有效");
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("消息详情").setMessage(detail)
                        .setPositiveButton("知道了", null).show();
            }
        });
        if (m.outgoing && Models.Message.STATUS_FAILED.equals(m.status)) {
            if (m.error != null && m.error.length() > 0) {
                TextView errView = Ui.text(this, m.error, 11, Ui.RED, false);
                errView.setMaxWidth(maxWidth);
                bubble.addView(errView);
            }
            Button retry = Ui.smallButton(this, "重试发送");
            retry.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    m.status = Models.Message.STATUS_SENDING;
                    engine.store().save();
                    buildMessages();
                    engine.sendMessage(m);
                }
            });
            bubble.addView(retry);
        }
        row.addView(bubble);
        return row;
    }

    private View buildInputBar() {
        LinearLayout bar = Ui.row(this);
        bar.setBackgroundColor(Color.WHITE);
        bar.setPadding(Ui.dp(this, 12), Ui.dp(this, 9), Ui.dp(this, 12), Ui.dp(this, 11));
        inputField = new EditText(this);
        inputField.setHint("输入消息");
        inputField.setTextSize(16);
        inputField.setMaxLines(4);
        inputField.setBackground(Ui.roundedStroke(Color.WHITE, Ui.BORDER, 20, this));
        inputField.setPadding(Ui.dp(this, 16), Ui.dp(this, 11),
                Ui.dp(this, 16), Ui.dp(this, 11));
        inputField.setLayoutParams(Ui.weight(1));
        bar.addView(inputField);
        View gap = new View(this);
        gap.setLayoutParams(new LinearLayout.LayoutParams(Ui.dp(this, 9), 1));
        bar.addView(gap);
        Button send = Ui.primaryButton(this, "发送");
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                Ui.dp(this, 76), Ui.dp(this, 48));
        send.setLayoutParams(slp);
        send.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                String text = inputField.getText().toString().trim();
                if (text.length() == 0) return;
                inputField.setText("");
                engine.sendText(currentPeer, text);
                buildMessages();
            }
        });
        bar.addView(send);
        return bar;
    }

    // ---------------- node tab ----------------

    private TextView infoLine(String label, String value) {
        TextView t = Ui.text(this, label + "：" + value, 13, Ui.MUTED, false);
        t.setPadding(0, Ui.dp(this, 3), 0, Ui.dp(this, 3));
        return t;
    }

    private String pollStatusText() {
        if (statusText != null && statusText.contains("正在收取")) return statusText;
        StringBuilder sb = new StringBuilder();
        if (engine.store().lastPollAt > 0) {
            sb.append("上次收信 ").append(Ui.formatTime(engine.store().lastPollAt));
        } else {
            sb.append("尚未收信");
        }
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

    private void buildNodeTab() {
        LinearLayout wrap = Ui.column(this);
        wrap.setPadding(Ui.dp(this, 16), Ui.dp(this, 14), Ui.dp(this, 16), Ui.dp(this, 14));

        LinearLayout hero = Ui.card(this);
        hero.addView(Ui.text(this, "🌐 公网节点", 19, Ui.TEXT, true));
        hero.addView(Ui.spacer(this, 6));
        hero.addView(Ui.text(this,
                "没有官方服务器。你的客户端就是节点：先 UDP 打洞公网直连，"
                        + "不行走公共中继（消息端到端加密，中继看不到正文），"
                        + "再不行走邮箱。局域网直连也保留。",
                13, Ui.MUTED, false));
        hero.addView(Ui.spacer(this, 10));
        hero.addView(infoLine("我的邮箱", engine.myEmail()));
        hero.addView(infoLine("公网中继", engine.mqttStatus()));
        hero.addView(infoLine("公网地址(STUN)",
                engine.publicAddress().length() > 0 ? engine.publicAddress() : "检测中/未获取"));
        hero.addView(infoLine("NAT 提示", engine.natHint()));
        hero.addView(infoLine("局域网节点", engine.isNodeRunning()
                ? "运行中 · 端口 " + engine.nodePort() : "已关闭"));
        hero.addView(infoLine("UDP 直连端口", String.valueOf(engine.store().udpPort)));
        hero.addView(infoLine("通道优先级", engine.store().channelPriority));
        hero.addView(infoLine("同时发邮箱副本", engine.store().alwaysMailCopy ? "开（防丢）" : "关"));
        hero.addView(Ui.spacer(this, 10));
        LinearLayout heroBtns = Ui.row(this);
        Button refreshNode = Ui.smallButton(this, "刷新公网状态");
        refreshNode.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                toast("正在刷新 STUN 与中继连接…");
                new Thread(new Runnable() {
                    public void run() {
                        engine.refreshPublicAddress();
                        runOnUiThread(new Runnable() {
                            public void run() { showMain(); }
                        });
                    }
                }, "mailnode-stun-ui").start();
            }
        });
        heroBtns.addView(refreshNode);
        Button restartNode = Ui.smallButton(this, "重启节点");
        restartNode.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                engine.restartNodeServices();
                toast("节点已重启");
                showMain();
            }
        });
        heroBtns.addView(restartNode);
        hero.addView(heroBtns);
        wrap.addView(hero);
        wrap.addView(Ui.spacer(this, 14));

        wrap.addView(Ui.text(this, "联系人在线与通道", 16, Ui.TEXT, true));
        wrap.addView(Ui.spacer(this, 8));
        if (engine.store().contacts.isEmpty()) {
            wrap.addView(Ui.text(this, "还没有联系人。添加联系人后这里显示对方公网在线状态。",
                    13, Ui.MUTED, false));
        }
        for (final Models.Contact c : engine.store().contacts.values()) {
            LinearLayout card = Ui.card(this);
            card.addView(Ui.text(this, (c.isOnline() ? "🟢 " : "⚪ ")
                    + c.displayName() + "  " + c.email, 14, Ui.TEXT, true));
            card.addView(Ui.text(this, engine.channelStatus(c.email)
                    + (c.lastOnline > 0
                    ? " · 最后在线 " + Ui.formatTime(c.lastOnline) : ""),
                    12, Ui.MUTED, false));
            if (c.udpHost.length() > 0) {
                card.addView(Ui.text(this, "公网候选地址 " + c.udpHost + ":" + c.udpPort, 12, Ui.MUTED, false));
            }
            if (c.lanHost.length() > 0) {
                card.addView(Ui.text(this, "局域网节点 " + c.lanHost + ":" + c.nodePort,
                        12, Ui.MUTED, false));
            }
            if (c.presenceNote.length() > 0) {
                card.addView(Ui.text(this, "⚠ " + c.presenceNote, 12, 0xFFB06A00, false));
            }
            LinearLayout btns = Ui.row(this);
            Button chatBtn = Ui.smallButton(this, "聊天");
            chatBtn.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    currentPeer = c.email;
                    currentTab = "chats";
                    showMain();
                }
            });
            btns.addView(chatBtn);
            Button entropyBtn = Ui.smallButton(this, "同步补齐");
            entropyBtn.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    engine.antiEntropyWith(c.email);
                    toast("已向对方节点请求补齐缺失消息");
                }
            });
            btns.addView(entropyBtn);
            card.addView(btns);
            wrap.addView(card);
            wrap.addView(Ui.spacer(this, 10));
        }

        wrap.addView(Ui.text(this, "局域网发现的节点", 16, Ui.TEXT, true));
        wrap.addView(Ui.spacer(this, 8));
        List<Models.Peer> peers = engine.onlinePeers();
        if (peers.isEmpty()) {
            wrap.addView(Ui.text(this,
                    "暂未发现局域网节点（同一 Wi-Fi 下打开邮聊会自动发现；公网互联不依赖这里）。",
                    13, Ui.MUTED, false));
        }
        for (final Models.Peer peer : peers) {
            LinearLayout card = Ui.card(this);
            card.addView(Ui.text(this, "🟢 " + peer.nickname + "  " + peer.email, 14, Ui.TEXT, true));
            card.addView(Ui.text(this, peer.host + ":" + peer.port, 12, Ui.MUTED, false));
            Button addBtn = Ui.smallButton(this, "加为联系人");
            addBtn.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    engine.addContact(peer.email, peer.nickname);
                    toast("已添加 " + peer.email);
                    showMain();
                }
            });
            card.addView(addBtn);
            wrap.addView(card);
            wrap.addView(Ui.spacer(this, 10));
        }

        wrap.addView(Ui.spacer(this, 6));
        LinearLayout manual = Ui.card(this);
        manual.addView(Ui.text(this, "手动添加节点 / 中继", 15, Ui.TEXT, true));
        manual.addView(Ui.spacer(this, 6));
        manual.addView(Ui.text(this,
                "对方公网 IP/域名 + 节点端口可直连；自建中继在设置里添加 broker 地址。",
                12, Ui.MUTED, false));
        final EditText hostField = Ui.input(this, "对方 IP 或域名");
        final EditText portField = Ui.input(this, "节点端口（默认 39210）");
        portField.setInputType(InputType.TYPE_CLASS_NUMBER);
        final EditText emailField = Ui.input(this, "对方邮箱");
        manual.addView(hostField);
        manual.addView(Ui.spacer(this, 8));
        manual.addView(portField);
        manual.addView(Ui.spacer(this, 8));
        manual.addView(emailField);
        manual.addView(Ui.spacer(this, 10));
        Button addNode = Ui.primaryButton(this, "添加手动节点");
        addNode.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                String host = hostField.getText().toString().trim();
                String email = emailField.getText().toString().trim().toLowerCase();
                int port = 39210;
                try {
                    port = Integer.parseInt(portField.getText().toString().trim());
                } catch (Exception ignored) { }
                if (host.length() == 0 || !MailNodeEngine.isValidEmail(email)) {
                    toast("请填对方 IP/域名和正确邮箱");
                    return;
                }
                try { engine.addManualPeer(host, port); } catch (Exception e) { toast("添加失败：" + e.getMessage()); return; }
                engine.addContact(email, "");
                toast("已添加手动节点 " + host + ":" + port);
                showMain();
            }
        });
        manual.addView(addNode);
        wrap.addView(manual);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(wrap);
        contentArea.addView(scroll, Ui.matchWeight());
    }

    private void buildSyncTab() {
        LinearLayout wrap = Ui.column(this);
        wrap.setPadding(Ui.dp(this, 16), Ui.dp(this, 14), Ui.dp(this, 16), Ui.dp(this, 14));

        LinearLayout hero = Ui.card(this);
        hero.addView(Ui.text(this, "🔄 Sync 多设备同步", 19, Ui.TEXT, true));
        hero.addView(Ui.spacer(this, 6));
        hero.addView(Ui.text(this,
                "同一邮箱在手机/Windows/Linux 登录，消息、联系人、已读状态、"
                        + "昵称设置会自动同步。同步数据经你的邮箱文件夹和加密中继传输，"
                        + "没有官方服务器。",
                13, Ui.MUTED, false));
        hero.addView(Ui.spacer(this, 10));
        hero.addView(infoLine("上次同步", engine.store().lastSyncAt > 0
                ? Ui.formatTime(engine.store().lastSyncAt) : "从未"));
        hero.addView(infoLine("同步结果", engine.store().lastSyncResult.length() > 0
                ? engine.store().lastSyncResult : "-"));
        hero.addView(infoLine("待同步记录", String.valueOf(engine.store().syncPending.size())));
        hero.addView(Ui.spacer(this, 10));
        Button syncNowBtn = Ui.primaryButton(this, "立即同步");
        syncNowBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                toast("正在同步…");
                new Thread(new Runnable() {
                    public void run() {
                        final String result = engine.syncNow();
                        runOnUiThread(new Runnable() {
                            public void run() {
                                toast(result);
                                showMain();
                            }
                        });
                    }
                }, "mailnode-sync-ui").start();
            }
        });
        hero.addView(syncNowBtn);
        wrap.addView(hero);
        wrap.addView(Ui.spacer(this, 14));

        LinearLayout switches = Ui.card(this);
        switches.addView(Ui.text(this, "同步开关", 15, Ui.TEXT, true));
        switches.addView(toggleRow("自动同步", engine.store().syncEnabled,
                new ToggleAction() {
                    public void apply(boolean on) {
                        engine.store().syncEnabled = on;
                        engine.store().save();
                    }
                }));
        switches.addView(toggleRow("邮箱同步（MailNodeSync 文件夹）", engine.store().syncViaMail,
                new ToggleAction() {
                    public void apply(boolean on) {
                        engine.store().syncViaMail = on;
                        engine.store().save();
                    }
                }));
        switches.addView(toggleRow("中继同步（加密）", engine.store().syncViaMqtt,
                new ToggleAction() {
                    public void apply(boolean on) {
                        engine.store().syncViaMqtt = on;
                        engine.store().save();
                    }
                }));
        wrap.addView(switches);
        wrap.addView(Ui.spacer(this, 14));

        wrap.addView(Ui.text(this, "我的设备", 16, Ui.TEXT, true));
        wrap.addView(Ui.spacer(this, 8));
        if (engine.store().devices.isEmpty()) {
            wrap.addView(Ui.text(this, "暂无设备记录，点「立即同步」后生成。",
                    13, Ui.MUTED, false));
        }
        for (Models.Device d : engine.store().devices.values()) {
            LinearLayout card = Ui.card(this);
            boolean mine = d.deviceId.equals(engine.store().deviceId);
            card.addView(Ui.text(this, (mine ? "📱 本机 · " : "💻 ")
                    + d.name + "（" + d.platform + "）", 14, Ui.TEXT, true));
            card.addView(Ui.text(this, "最后在线 "
                    + (d.lastSeen > 0 ? Ui.formatTime(d.lastSeen) : "-"), 12, Ui.MUTED, false));
            wrap.addView(card);
            wrap.addView(Ui.spacer(this, 10));
        }

        LinearLayout policy = Ui.card(this);
        policy.addView(Ui.text(this, "冲突策略", 15, Ui.TEXT, true));
        policy.addView(Ui.spacer(this, 6));
        policy.addView(Ui.text(this,
                "消息按 id 去重不会重复；联系人/昵称/设置/已读状态以最后修改为准（LWW）。"
                        + "与联系人节点相遇时还会交换消息清单，自动补齐缺失消息（反熵同步）。",
                13, Ui.MUTED, false));
        wrap.addView(policy);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(wrap);
        contentArea.addView(scroll, Ui.matchWeight());
    }

    private interface ToggleAction {
        void apply(boolean on);
    }

    private LinearLayout toggleRow(String label, boolean value, final ToggleAction action) {
        LinearLayout row = Ui.row(this);
        row.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 8));
        TextView text = Ui.text(this, label, 14, Ui.TEXT, false);
        text.setLayoutParams(Ui.weight(1));
        row.addView(text);
        final Button toggle = Ui.smallButton(this, value ? "开" : "关");
        toggle.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                boolean on = !"开".equals(toggle.getText().toString());
                toggle.setText(on ? "开" : "关");
                action.apply(on);
            }
        });
        row.addView(toggle);
        return row;
    }

    private LinearLayout sectionCard(String title) {
        LinearLayout card = Ui.card(this);
        card.addView(Ui.text(this, title, 16, Ui.TEXT, true));
        card.addView(Ui.spacer(this, 8));
        return card;
    }

    private Button actionButton(String label, View.OnClickListener listener) {
        Button b = Ui.smallButton(this, label);
        b.setOnClickListener(listener);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this, 46));
        lp.topMargin = Ui.dp(this, 6);
        b.setLayoutParams(lp);
        return b;
    }

    private void buildSettingsTab() {
        final Models.Account account = engine.store().account;
        LinearLayout wrap = Ui.column(this);
        wrap.setPadding(Ui.dp(this, 16), Ui.dp(this, 14), Ui.dp(this, 16), Ui.dp(this, 14));

        // ---- profile ----
        LinearLayout profile = Ui.card(this);
        LinearLayout profileRow = Ui.row(this);
        profileRow.addView(Ui.avatar(this, account.nickname, account.email, 56));
        LinearLayout profileTexts = Ui.column(this);
        profileTexts.setPadding(Ui.dp(this, 12), 0, 0, 0);
        profileTexts.addView(Ui.text(this, account.nickname, 18, Ui.TEXT, true));
        profileTexts.addView(Ui.text(this, account.email, 13, Ui.MUTED, false));
        profileTexts.addView(Ui.text(this, engine.mqttStatus(), 12, Ui.GREEN, false));
        profileRow.addView(profileTexts);
        profile.addView(profileRow);
        profile.addView(actionButton("修改昵称", new View.OnClickListener() {
            public void onClick(View v) {
                showTextDialog("昵称", account.nickname, new TextAction() {
                    public void apply(String value) {
                        if (value.trim().length() > 0) {
                            engine.store().account.nickname = value.trim(); engine.store().save(); engine.recordProfileChanged();
                            showMain();
                        }
                    }
                });
            }
        }));
        profile.addView(actionButton("头像颜色", new View.OnClickListener() {
            public void onClick(View v) {
                final String[] names = {"蓝", "绿", "紫", "橙", "粉", "青"};
                final int[] colors = {0xFF2E7CF6, 0xFF2E9E5B, 0xFF7B4FD0,
                        0xFFF08A1D, 0xFFE35D8F, 0xFF14919B};
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("头像颜色")
                        .setItems(names, new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int which) {
                                engine.store().account.avatarColor = colors[which];
                                engine.store().save();
                                engine.recordProfileChanged();
                                showMain();
                            }
                        }).show();
            }
        }));
        profile.addView(actionButton("复制我的节点名片", new View.OnClickListener() {
            public void onClick(View v) {
                copyText("邮聊 MailNode 名片\n邮箱: " + engine.myEmail()
                        + "\n昵称: " + account.nickname
                        + "\n公钥指纹: " + CryptoBox.fingerprint(engine.identity().publicKeyB64)
                        + "\n公网地址: " + engine.publicAddress());
                toast("名片已复制");
            }
        }));
        wrap.addView(profile);
        wrap.addView(Ui.spacer(this, 14));

        // ---- account & servers ----
        LinearLayout accountCard = sectionCard("账号与服务器");
        accountCard.addView(infoLine("IMAP", account.imapHost + ":" + account.imapPort
                + " " + account.imapSecurity));
        accountCard.addView(infoLine("实际可用 IMAP", account.imapWorking.length() > 0
                ? account.imapWorking : "未记录"));
        accountCard.addView(infoLine("SMTP", account.smtpHost + ":" + account.smtpPort
                + " " + account.smtpSecurity));
        accountCard.addView(infoLine("实际可用 SMTP", account.smtpWorking.length() > 0
                ? account.smtpWorking : "未记录"));
        accountCard.addView(infoLine("收信状态", pollStatusText()));
        accountCard.addView(actionButton("修改服务器设置", new View.OnClickListener() {
            public void onClick(View v) { showServerDialog(account); }
        }));
        accountCard.addView(actionButton("重新验证登录", new View.OnClickListener() {
            public void onClick(View v) {
                toast("正在验证 IMAP+SMTP…");
                new Thread(new Runnable() {
                    public void run() {
                        final MailNodeEngine.LoginResult r =
                                engine.testLogin(account.copy());
                        runOnUiThread(new Runnable() {
                            public void run() {
                                toast(r.ok ? "登录验证成功" : "验证失败：" + r.error);
                            }
                        });
                    }
                }, "mailnode-verify").start();
            }
        }));
        accountCard.addView(actionButton("退出登录", new View.OnClickListener() {
            public void onClick(View v) {
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("退出登录")
                        .setMessage("本地消息与联系人会保留，重新登录同一邮箱即可继续。")
                        .setPositiveButton("退出", new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int w) {
                                engine.logout(false);
                                stopPollService();
                                currentPeer = "";
                                showLogin();
                            }
                        })
                        .setNegativeButton("取消", null)
                        .show();
            }
        }));
        wrap.addView(accountCard);
        wrap.addView(Ui.spacer(this, 14));

        // ---- public node ----
        LinearLayout nodeCard = sectionCard("公网节点");
        nodeCard.addView(toggleRow("公网节点（中继+打洞）", engine.store().publicNodeEnabled,
                new ToggleAction() {
                    public void apply(boolean on) {
                        engine.store().publicNodeEnabled = on;
                        engine.store().save();
                        engine.restartNodeServices();
                    }
                }));
        nodeCard.addView(toggleRow("局域网节点", engine.store().nodeEnabled,
                new ToggleAction() {
                    public void apply(boolean on) {
                        engine.store().nodeEnabled = on;
                        engine.store().save();
                        engine.restartNodeServices();
                    }
                }));
        nodeCard.addView(toggleRow("同时发邮箱副本（防丢）", engine.store().alwaysMailCopy,
                new ToggleAction() {
                    public void apply(boolean on) {
                        engine.store().alwaysMailCopy = on;
                        engine.store().save();
                    }
                }));
        nodeCard.addView(infoLine("中继状态", engine.mqttStatus()));
        nodeCard.addView(infoLine("公网地址", engine.publicAddress().length() > 0
                ? engine.publicAddress() : "未获取"));
        nodeCard.addView(actionButton("中继 broker 列表（增删/自建）",
                new View.OnClickListener() {
                    public void onClick(View v) { showListDialog("broker",
                            engine.store().brokers, "格式 host:端口:tls 或 host:端口:plain，"
                                    + "自建中继填你的服务器地址"); }
                }));
        nodeCard.addView(actionButton("STUN 服务器列表", new View.OnClickListener() {
            public void onClick(View v) { showListDialog("stun",
                    engine.store().stunServers, "格式 host:端口"); }
        }));
        nodeCard.addView(actionButton("通道优先级", new View.OnClickListener() {
            public void onClick(View v) {
                final String[] options = {
                        "udp,relay,node,mail（推荐）",
                        "relay,udp,node,mail",
                        "node,udp,relay,mail",
                        "mail,relay,udp,node"};
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("通道优先级（当前 " + engine.store().channelPriority + "）")
                        .setItems(options, new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int which) {
                                engine.store().channelPriority =
                                        options[which].split("（")[0];
                                engine.store().save();
                                showMain();
                            }
                        }).show();
            }
        }));
        nodeCard.addView(actionButton("端口设置（节点/UDP）", new View.OnClickListener() {
            public void onClick(View v) { showPortsDialog(); }
        }));
        wrap.addView(nodeCard);
        wrap.addView(Ui.spacer(this, 14));

        // ---- sync ----
        LinearLayout syncCard = sectionCard("Sync 同步");
        syncCard.addView(toggleRow("自动同步", engine.store().syncEnabled,
                new ToggleAction() {
                    public void apply(boolean on) {
                        engine.store().syncEnabled = on;
                        engine.store().save();
                    }
                }));
        syncCard.addView(infoLine("上次同步", engine.store().lastSyncAt > 0
                ? Ui.formatTime(engine.store().lastSyncAt) + " · "
                + engine.store().lastSyncResult : "从未"));
        syncCard.addView(actionButton("打开 Sync 页", new View.OnClickListener() {
            public void onClick(View v) {
                currentTab = "sync";
                showMain();
            }
        }));
        wrap.addView(syncCard);
        wrap.addView(Ui.spacer(this, 14));

        // ---- notifications ----
        LinearLayout notifyCard = sectionCard("通知与后台");
        notifyCard.addView(toggleRow("新消息通知", engine.store().notifyEnabled,
                new ToggleAction() {
                    public void apply(boolean on) {
                        engine.store().notifyEnabled = on;
                        engine.store().save();
                    }
                }));
        notifyCard.addView(toggleRow("后台收取（前台服务）", engine.store().backgroundNotify,
                new ToggleAction() {
                    public void apply(boolean on) {
                        engine.store().backgroundNotify = on;
                        engine.store().save();
                        if (on) startPollServiceIfEnabled(); else stopPollService();
                    }
                }));
        notifyCard.addView(actionButton("轮询间隔：" + engine.store().pollSeconds + " 秒",
                new View.OnClickListener() {
                    public void onClick(View v) {
                        final int[] options = {15, 30, 60, 120, 300};
                        String[] labels = new String[options.length];
                        for (int i = 0; i < options.length; i++) labels[i] = options[i] + " 秒";
                        new AlertDialog.Builder(MainActivity.this)
                                .setTitle("轮询间隔")
                                .setItems(labels, new DialogInterface.OnClickListener() {
                                    public void onClick(DialogInterface d, int which) {
                                        engine.store().pollSeconds = options[which];
                                        engine.store().save();
                                        showMain();
                                    }
                                }).show();
                    }
                }));
        wrap.addView(notifyCard);
        wrap.addView(Ui.spacer(this, 14));

        // ---- storage ----
        LinearLayout storageCard = sectionCard("存储与备份");
        storageCard.addView(infoLine("消息数", String.valueOf(engine.store().messages.size())));
        storageCard.addView(infoLine("联系人数", String.valueOf(engine.store().contacts.size())));
        storageCard.addView(infoLine("本地占用", (engine.store().storageBytes() / 1024) + " KB"));
        storageCard.addView(actionButton("导出备份（复制 JSON）", new View.OnClickListener() {
            public void onClick(View v) {
                copyText(engine.store().exportBackup());
                toast("备份已复制（不含授权码与私钥）");
            }
        }));
        storageCard.addView(actionButton("导入备份（粘贴 JSON）", new View.OnClickListener() {
            public void onClick(View v) {
                showTextDialog("导入备份 JSON", "", new TextAction() {
                    public void apply(String value) {
                        try {
                            String added = engine.store().importBackup(value);
                            toast("导入完成：" + added);
                            showMain();
                        } catch (Exception e) {
                            toast("导入失败：" + e.getMessage());
                        }
                    }
                });
            }
        }));
        storageCard.addView(actionButton("清理缓存（日志/过期在线状态）",
                new View.OnClickListener() {
                    public void onClick(View v) {
                        engine.store().clearCache();
                        toast("缓存已清理");
                        showMain();
                    }
                }));
        storageCard.addView(actionButton("清空全部数据", new View.OnClickListener() {
            public void onClick(View v) {
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("清空全部数据")
                        .setMessage("消息、联系人、密钥都会删除且不可恢复，确定？")
                        .setPositiveButton("清空", new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int w) {
                                engine.logout(true);
                                stopPollService();
                                currentPeer = "";
                                showLogin();
                            }
                        })
                        .setNegativeButton("取消", null)
                        .show();
            }
        }));
        wrap.addView(storageCard);
        wrap.addView(Ui.spacer(this, 14));

        // ---- security ----
        LinearLayout securityCard = sectionCard("安全");
        securityCard.addView(infoLine("我的公钥指纹", CryptoBox.fingerprint(engine.identity().publicKeyB64)));
        securityCard.addView(Ui.text(this,
                "授权码仅保存在本机（混淆存储，非加密），请使用可随时撤销的授权码/应用专用密码，"
                        + "不要填邮箱主密码。节点/中继消息有签名，中继消息端到端加密。",
                12, Ui.MUTED, false));
        for (final Models.Contact c : engine.store().contacts.values()) {
            if (!c.keyPinned) continue;
            LinearLayout row = Ui.row(this);
            TextView text = Ui.text(this, "🔒 " + c.email + "\n"
                    + CryptoBox.fingerprint(c.publicKey), 12, Ui.TEXT, false);
            text.setLayoutParams(Ui.weight(1));
            row.addView(text);
            Button reset = Ui.smallButton(this, "重置");
            reset.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    c.publicKey = "";
                    c.keyPinned = false;
                    engine.store().save();
                    toast("已重置 " + c.email + " 的锁定公钥");
                    showMain();
                }
            });
            row.addView(reset);
            securityCard.addView(row);
        }
        wrap.addView(securityCard);
        wrap.addView(Ui.spacer(this, 14));

        // ---- diagnostics ----
        LinearLayout diagCard = sectionCard("诊断");
        diagCard.addView(actionButton("连接诊断（逐步检测）", new View.OnClickListener() {
            public void onClick(View v) { runDiagnostics(false); }
        }));
        diagCard.addView(actionButton("收信专项诊断", new View.OnClickListener() {
            public void onClick(View v) { runDiagnostics(true); }
        }));
        diagCard.addView(actionButton("给自己发测试消息并确认到达",
                new View.OnClickListener() {
                    public void onClick(View v) { runSelfTest(engine.myEmail()); }
                }));
        diagCard.addView(actionButton("双账号自测（发到另一个邮箱）",
                new View.OnClickListener() {
                    public void onClick(View v) {
                        showTextDialog("另一个邮箱地址", "", new TextAction() {
                            public void apply(String value) {
                                String target = value.trim().toLowerCase();
                                if (!MailNodeEngine.isValidEmail(target)) {
                                    toast("邮箱格式不正确");
                                    return;
                                }
                                runSelfTest(target);
                            }
                        });
                    }
                }));
        diagCard.addView(actionButton("查看/复制日志", new View.OnClickListener() {
            public void onClick(View v) {
                StringBuilder sb = new StringBuilder();
                for (String line : engine.store().logLines) sb.append(line).append('\n');
                showTextResult("运行日志", sb.length() > 0 ? sb.toString() : "暂无日志");
            }
        }));
        wrap.addView(diagCard);
        wrap.addView(Ui.spacer(this, 14));

        // ---- about ----
        LinearLayout aboutCard = sectionCard("关于");
        aboutCard.addView(infoLine("版本", "邮聊 MailNode " + MailNodeEngine.VERSION));
        aboutCard.addView(infoLine("协议", "SMTP/IMAP + MQTT 中继 + UDP 打洞 + 节点直连"));
        aboutCard.addView(actionButton("检查更新（GitHub Releases）",
                new View.OnClickListener() {
                    public void onClick(View v) {
                        openUrl("https://github.com/fly024089-sketch/mailnode-chat/releases");
                    }
                }));
        aboutCard.addView(actionButton("开源地址", new View.OnClickListener() {
            public void onClick(View v) {
                openUrl("https://github.com/fly024089-sketch/mailnode-chat");
            }
        }));
        wrap.addView(aboutCard);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(wrap);
        contentArea.addView(scroll, Ui.matchWeight());
    }

    private interface TextAction {
        void apply(String value);
    }

    private void showTextDialog(String title, String initial, final TextAction action) {
        final EditText field = Ui.input(this, title);
        field.setText(initial);
        if (initial.length() > 200) field.setMinLines(6);
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(field)
                .setPositiveButton("确定", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        action.apply(field.getText().toString());
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showTextResult(String title, final String text) {
        TextView view = Ui.text(this, text, 12, Ui.TEXT, false);
        view.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 12));
        view.setTextIsSelectable(true);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(view);
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(scroll)
                .setPositiveButton("复制全部", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        copyText(text);
                        toast("已复制，可粘贴发给开发者定位问题");
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void copyText(String text) {
        ClipboardManager clipboard =
                (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard != null) {
            clipboard.setPrimaryClip(ClipData.newPlainText("mailnode", text));
        }
    }

    private void openUrl(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception e) {
            copyText(url);
            toast("无法打开浏览器，链接已复制");
        }
    }

    private void showServerDialog(final Models.Account account) {
        LinearLayout form = Ui.column(this);
        form.setPadding(Ui.dp(this, 20), Ui.dp(this, 8), Ui.dp(this, 20), Ui.dp(this, 8));
        final EditText imapHost = Ui.input(this, "IMAP 服务器");
        imapHost.setText(account.imapHost);
        final EditText imapPort = Ui.input(this, "IMAP 端口");
        imapPort.setText(String.valueOf(account.imapPort));
        imapPort.setInputType(InputType.TYPE_CLASS_NUMBER);
        final EditText smtpHost = Ui.input(this, "SMTP 服务器");
        smtpHost.setText(account.smtpHost);
        final EditText smtpPort = Ui.input(this, "SMTP 端口");
        smtpPort.setText(String.valueOf(account.smtpPort));
        smtpPort.setInputType(InputType.TYPE_CLASS_NUMBER);
        form.addView(imapHost);
        form.addView(Ui.spacer(this, 8));
        form.addView(imapPort);
        form.addView(Ui.spacer(this, 8));
        form.addView(smtpHost);
        form.addView(Ui.spacer(this, 8));
        form.addView(smtpPort);
        form.addView(Ui.spacer(this, 8));
        form.addView(Ui.text(this,
                "加密方式按端口自动判断：993/465=SSL，143/587=STARTTLS。"
                        + "连接失败会自动尝试另一组端口。",
                12, Ui.MUTED, false));
        new AlertDialog.Builder(this)
                .setTitle("服务器设置")
                .setView(form)
                .setPositiveButton("保存", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        Models.Account a = engine.store().account;
                        a.imapHost = imapHost.getText().toString().trim();
                        a.smtpHost = smtpHost.getText().toString().trim();
                        try {
                            a.imapPort = Integer.parseInt(imapPort.getText().toString().trim());
                        } catch (Exception ignored) { }
                        try {
                            a.smtpPort = Integer.parseInt(smtpPort.getText().toString().trim());
                        } catch (Exception ignored) { }
                        a.imapSecurity = a.imapPort == 143
                                ? Models.SEC_STARTTLS : Models.SEC_SSL;
                        a.smtpSecurity = a.smtpPort == 587
                                ? Models.SEC_STARTTLS : Models.SEC_SSL;
                        a.imapWorking = "";
                        a.smtpWorking = "";
                        engine.store().save();
                        toast("服务器设置已保存");
                        showMain();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showPortsDialog() {
        LinearLayout form = Ui.column(this);
        form.setPadding(Ui.dp(this, 20), Ui.dp(this, 8), Ui.dp(this, 20), Ui.dp(this, 8));
        final EditText nodePort = Ui.input(this, "局域网节点端口");
        nodePort.setText(String.valueOf(engine.store().nodePort));
        nodePort.setInputType(InputType.TYPE_CLASS_NUMBER);
        final EditText udpPort = Ui.input(this, "UDP 打洞端口");
        udpPort.setText(String.valueOf(engine.store().udpPort));
        udpPort.setInputType(InputType.TYPE_CLASS_NUMBER);
        form.addView(nodePort);
        form.addView(Ui.spacer(this, 8));
        form.addView(udpPort);
        new AlertDialog.Builder(this)
                .setTitle("端口设置")
                .setView(form)
                .setPositiveButton("保存并重启节点", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        try {
                            engine.store().nodePort =
                                    Integer.parseInt(nodePort.getText().toString().trim());
                        } catch (Exception ignored) { }
                        try {
                            engine.store().udpPort =
                                    Integer.parseInt(udpPort.getText().toString().trim());
                        } catch (Exception ignored) { }
                        engine.store().save();
                        engine.restartNodeServices();
                        showMain();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showListDialog(final String kind, final List<String> list, String hint) {
        LinearLayout form = Ui.column(this);
        form.setPadding(Ui.dp(this, 20), Ui.dp(this, 8), Ui.dp(this, 20), Ui.dp(this, 8));
        form.addView(Ui.text(this, hint, 12, Ui.MUTED, false));
        form.addView(Ui.spacer(this, 8));
        for (final String item : new ArrayList<String>(list)) {
            LinearLayout row = Ui.row(this);
            TextView text = Ui.text(this, item, 13, Ui.TEXT, false);
            text.setLayoutParams(Ui.weight(1));
            row.addView(text);
            Button remove = Ui.smallButton(this, "删除");
            remove.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    list.remove(item);
                    engine.store().save();
                    engine.restartNodeServices();
                    toast("已删除 " + item);
                }
            });
            row.addView(remove);
            form.addView(row);
        }
        final EditText addField = Ui.input(this, "新增一项");
        form.addView(Ui.spacer(this, 10));
        form.addView(addField);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(form);
        new AlertDialog.Builder(this)
                .setTitle("broker".equals(kind) ? "中继 broker 列表" : "STUN 服务器列表")
                .setView(scroll)
                .setPositiveButton("添加并重启节点", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        String value = addField.getText().toString().trim();
                        if (value.length() > 0 && !list.contains(value)) {
                            list.add(0, value);
                            engine.store().save();
                        }
                        engine.restartNodeServices();
                        showMain();
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void runDiagnostics(final boolean receiveOnly) {
        toast("诊断运行中（约十几秒）…");
        new Thread(new Runnable() {
            public void run() {
                List<Diagnostics.Step> steps = Diagnostics.run(engine, !receiveOnly, null);
                final String text = Diagnostics.format(steps);
                runOnUiThread(new Runnable() {
                    public void run() {
                        showTextResult(receiveOnly ? "收信专项诊断" : "连接诊断", text);
                        showMain();
                    }
                });
            }
        }, "mailnode-diagnostics").start();
    }

    private void runSelfTest(final String target) {
        toast("自测运行中…");
        new Thread(new Runnable() {
            public void run() {
                final String text = Diagnostics.dualAccountSelfTest(engine, target);
                runOnUiThread(new Runnable() {
                    public void run() {
                        showTextResult("双账号自测 → " + target, text);
                        showMain();
                    }
                });
            }
        }, "mailnode-selftest").start();
    }

    // ---------------- helpers ----------------

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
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
}
