# DNS tunnel server / سرور تونل DNS

## فارسی

تونل DNS در Fast VPN به یک سرور dnstt نیاز دارد. با یک سرور مجازی و یک دامنه:

۱. یک سرور اوبونتو ۲۰.۰۴ به بالا یا دبیان ۱۱ به بالا بیرون از ایران بگیرید.

۲. در پنل DNS دامنه (مثلا کلودفلر، با پراکسی خاموش) این دو رکورد را بسازید:

| نوع | نام | مقدار |
|---|---|---|
| A | `ns.example.com` | آی‌پی سرور |
| NS | `t.example.com` | `ns.example.com` |

۳. روی سرور با دسترسی root اجرا کنید:

```sh
curl -fsSL https://raw.githubusercontent.com/hadidevelop/fast-vpn/main/server/dnstt-setup.sh | sudo bash -s -- t.example.com
```

۴. اسکریپت یک لینک `dnstt://` و کد QR چاپ می‌کند. در برنامه: تونل DNS، «چسباندن لینک سرور» یا اسکن QR.

۵. در همان صفحه اسکنر را بزنید تا DNSهایی که از اینترنت شما تونل را رد می‌کنند پیدا شوند، و روی یکی بزنید.

ثبت رکورد NS ممکن است تا چند ساعت طول بکشد. بررسی: `dig +short NS t.example.com`.
لینک در `/etc/fastvpn-dnstt/link.txt` می‌ماند. حذف: `sudo bash dnstt-setup.sh --uninstall`.

## English

Fast VPN's DNS tunnel needs a dnstt server. With a VPS and a domain:

1. Get an Ubuntu 20.04+ or Debian 11+ server outside Iran.
2. At the domain's DNS host (e.g. Cloudflare, proxy off) add:
   - `A` record `ns.example.com` -> the server IP
   - `NS` record `t.example.com` -> `ns.example.com`
3. On the server, as root:
   ```sh
   curl -fsSL https://raw.githubusercontent.com/hadidevelop/fast-vpn/main/server/dnstt-setup.sh | sudo bash -s -- t.example.com
   ```
4. The script prints a `dnstt://` link and a QR code. In the app: DNS tunnel, Paste server link (or scan the QR).
5. Run the scanner on that screen to find resolvers your network lets the tunnel through, and tap one.

The script builds dnstt-server, makes a key pair, runs a SOCKS5 proxy
(microsocks) on 127.0.0.1 with a random login, and redirects UDP 53 to
dnstt-server on 5300 (systemd services `fastvpn-dnstt`, `fastvpn-socks`,
`fastvpn-dnstt-nat`). Options: `MTU`, `SOCKS_PORT`, `DNSTT_PORT`, `NO_AUTH=1`.
The link is kept in `/etc/fastvpn-dnstt/link.txt`; `--uninstall` removes it all.

Links from SlipNet/SlipGate (`slipnet://`, dnstt type) and dnstm (`dnst://`,
dnstt with a SOCKS backend) are imported too.
