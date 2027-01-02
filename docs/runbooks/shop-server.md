# The shop's own server

Design and tests: `docs/adr/ADR-S117-shop-server-package.md`. Not in use in any shop yet.

## What you need

- A computer that stays in the shop: 4 cores, 16 GB memory, SSD; Ubuntu Server 24.04 (64 bit).
- A second disk, always connected, formatted as ext4. It may be a USB disk.
- A battery (UPS) for the computer **and** the router.
- A fixed address for the computer, set in the router, for example `192.168.1.10`. It must never change.

In the computer's BIOS: start by itself when the power comes back. Set the clock and the time zone.

## Prepare the computer (once, with internet)

```bash
sudo apt update && sudo apt install -y docker.io docker-compose-v2 openssl curl
sudo mkdir -p /mnt/axen/second
lsblk -f                                  # find the second disk and its UUID
echo 'UUID=<uuid> /mnt/axen/second ext4 defaults,nofail,x-systemd.device-timeout=10s 0 2' | sudo tee -a /etc/fstab
sudo systemctl daemon-reload && sudo mount -a && mountpoint /mnt/axen/second
```

`nofail` matters: without it the computer does not start when the disk is broken.

## Install

Make the package on our side with `infra/shop/make-package.sh` and copy the folder to the computer.

```bash
sudo ./install.sh --address 192.168.1.10 --disk /mnt/axen/second --timezone Africa/Juba
```

At the end it shows the **recovery password**. Write it on paper and keep it outside the shop. Without it a broken
computer cannot be replaced and the backups cannot be opened.

If the first start fails, look at `sudo docker logs axen-shop-api-1`. Before trying again, remove `/srv/axen-shop` and the
folder `axen-shop` on the second disk, but only when no shop data was entered yet.

Then:

1. **Licence.** The program runs 14 days without one and is read-only after that. Settings → Licence shows the
   fingerprint; send it to us and load the `.lic` file there. This needs no internet.
2. **Company.** On the computer itself: `POST http://127.0.0.1:3001/api/v1/organizations/bootstrap`
   (`docs/runbooks/inventory-production-server.md` §5).
3. **Each till and office computer.** Open `http://192.168.1.10/axen-shop.crt`, install it as a *trusted root
   certificate*, restart the browser and open `https://192.168.1.10`. There must be no warning. Then register each till:
   Settings → Offline Devices → Register this browser.
4. **Android.** Server address `http://192.168.1.10/api/v1/`.
5. Ten minutes after the installation `http://192.168.1.10/status` must be green (the first backup of the program needs a while).
6. Pull the power plug once while nobody sells. After about 5 minutes `http://192.168.1.10/status` must be green again.

## Every day

Look at `http://192.168.1.10/status`. Green: nothing to do. Red: the line says what is wrong.

| Line | What to do |
|---|---|
| the second disk is not connected | Connect it. If it is broken: mount a new one at the same place, then `sudo axen-shop use-disk` |
| no full copy, or a gap in the log | Wait 10 minutes; it repairs itself. If not: `sudo axen-shop backup` and read the message |
| the clock is wrong | Correct it before anybody sells |
| only … GB free | Call us |
| program does not answer | Wait 5 minutes after a start. Then `sudo axen-shop logs api` and call us. Registered tills go on selling |

## Update

With the package on the computer: `sudo axen-shop update <folder>`. Best after closing. The server is away for about 3
minutes; registered tills sell offline. If the new version does not start, the old one comes back by itself. To go back
later: `sudo axen-shop undo-update`; this takes out everything entered since the update.

## The computer is broken

1. New computer, prepared as above, with **the same address**, and the second disk of the old one.
2. `sudo /mnt/axen/second/axen-shop/version/<version>/install.sh --restore /mnt/axen/second` and the recovery password.
3. Look at the status page. The tills and phones need no new certificate and send what is missing by themselves. Then
   follow `docs/OPERATIONS.md` §7c, point 3.

Without the second disk only the last online backup is left: call us.

## Something wrong was entered, back to an earlier moment

`sudo axen-shop restore "2027-01-02 15:04:05"`, in **UTC**. Everything after that moment is gone from the database; the
present state is kept in `/srv/axen-shop/pg.old-…`. Tills with unsent sales send them again afterwards.

## The online copy

On the online server: Docker, a name (or fixed address) and one free UDP port per shop. Unpack the package **of the version
the shop has** and run there:

```bash
sudo online/axen-online new myshop online.example.com 51821 8101     # UDP port for the line, local port for the pages
```

It prints the path of `for-the-shop.conf`. That file holds keys: carry it to the shop's computer, use it, delete it.

```bash
sudo axen-shop connect for-the-shop.conf      # in the shop; restarts the program (2 minutes)
sudo online/axen-online start myshop          # online, afterwards
```

Put the web server of the online machine in front of `127.0.0.1:8101` with its certificate (`proxy_pass`, with
`X-Forwarded-For` and `X-Forwarded-Proto`, `proxy_buffering off`). A timer runs `axen-online watch` every 5 minutes:
copy `axen-online-watch.service` (put the folder of the package in place of `@PACKAGE@`) and `.timer` from `online/` to
`/etc/systemd/system/` and enable the timer.

- `axen-online status`: how old the copy is. Every page of the copy says it too.
- **After an update of the shop** the copy stands still and `status` says so. Bring the same package to the online
  server and run its `online/axen-online start myshop`. The old copy answers until the new one is complete.
- The shop's backups and files go to the online server by themselves once the line is there.

## The shop's computer and its second disk are both lost

Install a new shop computer with an empty database, then bring back the last encrypted backup from
`/srv/axen-online/<shop>/files/backups` (rclone `crypt` with the recovery password, then `docs/OPERATIONS.md` §6). The copy
is usually newer than that backup: call us before anything is entered, the copy can be used instead.
