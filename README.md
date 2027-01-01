# phone-backup

[Français](README.fr.md)

Backs up Android phones to your own Linux server when they join the home Wi-Fi, with a history of the previous backups. No cloud, no third-party library.

- **Android application** (Android 14+): photos, videos, documents, contacts, SMS, MMS, call log, calendars, list of applications, and WhatsApp (can be turned off).
- **Receiver** (`server/`, Python 3.11+, standard library only): one space per phone, dated images in the layout of [dirvish](https://dirvish.org), readable by [ha-host-agent](https://github.com/Elwinmage/ha-host-agent).

## Server (Docker)

```bash
cd server
cp .env.example .env        # set DATA_DIR, ADDRESS and HOME_SSID
sudo docker compose up -d --build
```

The same command updates it. The phones need TCP port 8787. The container starts as root only to take ownership of the two directories if they are empty, then runs as `PUID:PGID`.

```bash
alias phone-backup='sudo docker exec -it phone-backup phone-backup'
phone-backup pair "Galaxy Elwin"             # code valid 15 minutes, single use, and QR code
phone-backup pair "Galaxy Elwin" --replace   # new or reset phone, same history
phone-backup restore "Galaxy Elwin"          # read its backups from another phone
phone-backup list
phone-backup revoke galaxy-elwin             # the backups are kept
```

`DATA_DIR` must be a single filesystem. Keep `STATE_DIR` as it is if ha-host-agent watches this server, and back it up too: it holds the certificate the phones trust.

### Moving from the installation without Docker

The phones stay paired. Set the same `DATA_DIR` in `.env`, then:

```bash
sudo systemctl disable --now phone-backup
sudo chown -R 1000:1000 /srv/phone-backup /var/lib/phone-backup   # DATA_DIR, STATE_DIR
sudo rm /usr/local/bin/phone-backup
```

### Without Docker

`sudo server/packaging/install.sh --data /srv/phone-backup --address 192.168.0.4 --ssid "MY-WIFI"` creates a systemd service, configured in `/etc/phone-backup/config.toml`.

## Phone (Samsung)

1. Turn off *Settings > Security and privacy > Auto Blocker* for the installation, install the APK, then turn it back on. While it is on, updates of the application are blocked too.
2. Enter the address and the code, press *Pair*, then allow each kind of data.
3. If SMS or calls are refused as a "restricted setting": settings of the application, menu ⋮, *Allow restricted settings*.
4. Allow the backup in the background and turn off the pause of unused apps: otherwise Android withdraws the permissions after a few months without opening the application. Then press *Back up now*. This first run has no time limit; it needs Wi-Fi and resumes where it stopped.

Afterwards, a backup starts when the phone joins the Wi-Fi (at most one an hour), and is attempted every 3 hours. The name of the Wi-Fi is only used if you allow the location "all the time", as Android requires. In every case, the certificate of the server is checked before anything is sent.

## Monitoring

[ha-host-agent](https://github.com/Elwinmage/ha-host-agent) finds the phones by itself when its agent runs on this server: last backup, files still to send, alert after 3 days (warning) and 7 days (critical) without a complete backup, or when a kind of data is no longer received.

## What is kept

```
<data_dir>/galaxy-elwin/
  20261225-193000/
    summary  log  manifest.json
    tree/Photos/DCIM/Camera/...
    tree/Contacts/contacts.vcf
    tree/Messages/sms.xml  mms.json  mms/
    tree/Calls/calls.json  tree/Calendar/*.ics  tree/Apps/apps.json
    tree/Documents/...
```

- Photos, videos and WhatsApp media deleted from the phone stay in every new image. If a photo is replaced, the former one stays next to it as `name~hash.jpg`.
- Everything else follows the history: the last 10 images, one a day for 30 days, one a month for 12 months.
- A file unchanged between images takes its space once (hard links). **Never edit a file in an image: it would change in all of them. Copy it.** This is a history, not a second copy: back up `data_dir` to another disk.

## Restore on another phone

On the server, with the name or identifier of the former phone (see `phone-backup list`):

```bash
phone-backup restore "Galaxy Elwin"
```

This code gives the new phone a **read-only** access for 7 days: the server refuses any request that writes, and no image expires meanwhile. Do not use `pair` before the end.

1. Sign in to the Google and Samsung accounts, and install WhatsApp **without opening it**.
2. Install the APK, enter the code, choose the image and the data, press *Restore*. It resumes after an interruption, and can be run again without duplicates.
3. Android only lets the default SMS application write messages: accept, then choose the usual application again when asked. Photos and the rest are only copied after that, as Android may kill the application at this moment. SMS received meanwhile are kept, a MMS may be lost.
4. Press *Import the contacts* if they did not come back with the account, and reinstall the applications from the list.
5. Open WhatsApp with the same phone number and accept the local backup. If it was end-to-end encrypted, its password or key is required.
6. Press *Finish*, then run `phone-backup pair "Galaxy Elwin" --replace` to back up the new phone with the same history.

Nothing is overwritten on the phone: a photo with the name of another one is written next to it. Restored calendars are separate local ones. To get files without a phone, **copy** them from `tree/` (as root).

## Limits

- Private data and settings of other applications are not reachable without root.
- RCS chats are only saved if the messaging application puts them in the Android SMS/MMS store.
- WhatsApp backups are encrypted: keep your WhatsApp key or password elsewhere.
- Files are transferred encrypted, but stored in clear on the server, readable by root and the service.

## Build

GitHub Actions builds a test APK on each push. For versions that update each other, create a key once with `scripts/make-keystore.sh`, store the two secrets it names, then run the *Release* workflow.
