package com.hhhj.mailnode.core;

import java.util.HashMap;
import java.util.Map;

/** Known mailbox provider IMAP/SMTP endpoints. */
public final class ProviderPresets {
    private ProviderPresets() {}

    public static class Preset {
        public final String name;
        public final String imapHost;
        public final int imapPort;
        public final String smtpHost;
        public final int smtpPort;
        public final String smtpSecurity;
        public final String hint;

        Preset(String name, String imapHost, String smtpHost, int smtpPort,
               String smtpSecurity, String hint) {
            this.name = name;
            this.imapHost = imapHost;
            this.imapPort = 993;
            this.smtpHost = smtpHost;
            this.smtpPort = smtpPort;
            this.smtpSecurity = smtpSecurity;
            this.hint = hint;
        }
    }

    private static final Map<String, Preset> BY_DOMAIN = new HashMap<String, Preset>();

    private static void put(String[] domains, Preset p) {
        for (String d : domains) BY_DOMAIN.put(d, p);
    }

    static {
        put(new String[]{"qq.com", "foxmail.com", "vip.qq.com"},
                new Preset("QQ邮箱", "imap.qq.com", "smtp.qq.com", 465, Models.SEC_SSL,
                        "QQ邮箱必须填授权码（不是 QQ 密码）：电脑打开 mail.qq.com → 设置 → 账户 → POP3/IMAP/SMTP/Exchange/CardDAV 服务 → 开启「IMAP/SMTP服务」→ 按提示短信验证 → 生成授权码（16位字母），把授权码填到密码处。服务器 imap.qq.com:993 / smtp.qq.com:465（SSL），失败会自动回退 587。"));
        put(new String[]{"163.com", "vip.163.com"},
                new Preset("网易163邮箱", "imap.163.com", "smtp.163.com", 465, Models.SEC_SSL,
                        "163邮箱请在网页版 设置→POP3/SMTP/IMAP 中开启服务，并填写客户端授权密码。"));
        put(new String[]{"126.com"},
                new Preset("网易126邮箱", "imap.126.com", "smtp.126.com", 465, Models.SEC_SSL,
                        "126邮箱请开启 IMAP/SMTP 服务并填写客户端授权密码。"));
        put(new String[]{"yeah.net"},
                new Preset("网易Yeah邮箱", "imap.yeah.net", "smtp.yeah.net", 465, Models.SEC_SSL,
                        "Yeah邮箱请开启 IMAP/SMTP 服务并填写客户端授权密码。"));
        put(new String[]{"gmail.com", "googlemail.com"},
                new Preset("Gmail", "imap.gmail.com", "smtp.gmail.com", 587, Models.SEC_STARTTLS,
                        "Gmail 需开启两步验证后生成“应用专用密码”，填应用专用密码（不是 Google 账号密码）。"));
        put(new String[]{"outlook.com", "hotmail.com", "live.com", "msn.com", "outlook.cn"},
                new Preset("Outlook", "outlook.office365.com", "smtp.office365.com", 587, Models.SEC_STARTTLS,
                        "Outlook 若开启了两步验证，请填写应用密码。部分账号可能需要先在网页版开启 IMAP。"));
        put(new String[]{"yahoo.com", "yahoo.cn", "ymail.com"},
                new Preset("Yahoo邮箱", "imap.mail.yahoo.com", "smtp.mail.yahoo.com", 465, Models.SEC_SSL,
                        "Yahoo 需在账号安全中生成应用专用密码后填写。"));
        put(new String[]{"icloud.com", "me.com", "mac.com"},
                new Preset("iCloud邮箱", "imap.mail.me.com", "smtp.mail.me.com", 587, Models.SEC_STARTTLS,
                        "iCloud 需在 Apple ID 中生成 App 专用密码后填写。"));
        put(new String[]{"sina.com", "sina.cn"},
                new Preset("新浪邮箱", "imap.sina.com", "smtp.sina.com", 465, Models.SEC_SSL,
                        "新浪邮箱请在设置中开启 IMAP/SMTP 服务，填写授权码。"));
        put(new String[]{"aliyun.com"},
                new Preset("阿里云邮箱", "imap.aliyun.com", "smtp.aliyun.com", 465, Models.SEC_SSL,
                        "阿里云邮箱请开启 IMAP/SMTP 服务，填写授权码或密码。"));
        put(new String[]{"139.com"},
                new Preset("139邮箱", "imap.139.com", "smtp.139.com", 465, Models.SEC_SSL,
                        "139邮箱请开启 IMAP/SMTP 服务，填写授权码。"));
        put(new String[]{"189.cn"},
                new Preset("189邮箱", "imap.189.cn", "smtp.189.cn", 465, Models.SEC_SSL,
                        "189邮箱请开启 IMAP/SMTP 服务，填写授权码。"));
        put(new String[]{"sohu.com"},
                new Preset("搜狐邮箱", "imap.sohu.com", "smtp.sohu.com", 465, Models.SEC_SSL,
                        "搜狐邮箱请开启 IMAP/SMTP 服务，填写授权码。"));
        put(new String[]{"tom.com"},
                new Preset("TOM邮箱", "imap.tom.com", "smtp.tom.com", 465, Models.SEC_SSL,
                        "TOM邮箱请开启 IMAP/SMTP 服务，填写授权码。"));
        put(new String[]{"zoho.com", "zohomail.com"},
                new Preset("Zoho邮箱", "imap.zoho.com", "smtp.zoho.com", 465, Models.SEC_SSL,
                        "Zoho 若开启两步验证，请填写应用专用密码。"));
        put(new String[]{"proton.me", "protonmail.com"},
                new Preset("Proton Mail", "127.0.0.1", "127.0.0.1", 1025, Models.SEC_STARTTLS,
                        "Proton Mail 不直接提供 IMAP/SMTP，需先在本机运行 Proton Mail Bridge，再在高级设置中填 Bridge 的地址与端口。"));
    }

    public static String domainOf(String email) {
        if (email == null) return "";
        int at = email.lastIndexOf('@');
        return at < 0 ? "" : email.substring(at + 1).trim().toLowerCase();
    }

    /** Returns preset or null for unknown domains. */
    public static Preset forEmail(String email) {
        return BY_DOMAIN.get(domainOf(email));
    }

    /** Fill account server fields from preset, or imap./smtp. defaults for unknown domains. */
    public static Preset applyTo(Models.Account a) {
        Preset p = forEmail(a.email);
        if (p != null) {
            a.imapHost = p.imapHost;
            a.imapPort = p.imapPort;
            a.imapSecurity = Models.SEC_SSL;
            a.smtpHost = p.smtpHost;
            a.smtpPort = p.smtpPort;
            a.smtpSecurity = p.smtpSecurity;
        } else {
            String d = domainOf(a.email);
            a.imapHost = "imap." + d;
            a.imapPort = 993;
            a.imapSecurity = Models.SEC_SSL;
            a.smtpHost = "smtp." + d;
            a.smtpPort = 465;
            a.smtpSecurity = Models.SEC_SSL;
        }
        return p;
    }

    public static String hintFor(String email) {
        Preset p = forEmail(email);
        if (p != null) return p.hint;
        return "未识别的邮箱域名，将默认使用 imap." + domainOf(email) + " / smtp." + domainOf(email)
                + "，如不对请在高级设置中手动填写服务器。密码处请填授权码/应用专用密码。";
    }
}
