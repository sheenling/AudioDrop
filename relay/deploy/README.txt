AudioDrop Relay server - offline package README
===============================================

Package contents
----------------
  bin/audiodrop-server                 Relay server (static binary, no libc/cgo)
  bin/audiodrop-agent                  Optional audio source / recorder agent
                                       (only present when built with libopus)
  scripts/install.sh                   Offline installer (systemd)
  scripts/uninstall.sh                 Uninstaller (keeps config unless --purge;
                                       pass --dir DIR if install.sh used a custom --dir)
  systemd/audiodrop-server.service     Server unit
  systemd/audiodrop-agent.service      Agent unit (only present when built with libopus;
                                       installed but NOT enabled)
  README.txt                           This file
  THIRD-PARTY-NOTICES.txt              Third-party licenses

Requirements
------------
  * Linux x86_64 (amd64) or aarch64 (arm64) with systemd
  * root (sudo) for installation
  * one free public TCP port (default 443)
  * No internet access is needed for installation; the package does not
    download anything and does not probe your public IP. Pass the public
    IP address and/or DNS name explicitly with --host.

Protocol in one paragraph
-------------------------
  AudioDrop Relay (ARP/1) is a single-port TLS/TCP audio relay. Clients dial
  out to the server, authenticate with an HMAC-SHA256 token (embedded in an
  invite code), publish Opus streams and subscribe to other publishers'
  streams. The server forwards Opus packets per stream without transcoding,
  mixing or rewriting timestamps. TLS 1.3 is preferred, TLS 1.2 is the
  minimum (AEAD suites only). The server certificate is issued by a private
  CA generated on this machine during installation; clients trust only the
  CA carried inside the invite code. The wire schema is protos/relay.proto in
  the AudioDrop source repository.

Quick install
-------------
  unzip AudioDrop-server-linux-amd64.zip
  cd AudioDrop-server-linux-amd64
  sudo ./scripts/install.sh --host 203.0.113.10 --port 443

  Replace 203.0.113.10 with the public IP address and/or DNS name clients
  will use to reach this server. --host is repeatable:
    sudo ./scripts/install.sh --host 203.0.113.10 --host relay.example.com

  What install.sh does:
    1. Checks root, systemd and that the TCP port is free. If another process
       listens on the port, it stops and asks you to choose --port instead of
       killing anything.
    2. Creates the system user/group "audiodrop".
    3. Copies binaries to /opt/audiodrop/bin/.
    4. Creates /var/lib/audiodrop (0750 audiodrop:audiodrop).
    5. Runs:
         audiodrop-server init --dir /etc/audiodrop --host <host> --port <port>
       which generates (offline):
         /etc/audiodrop           0750 root:audiodrop
         /etc/audiodrop/ca.key    0600 root:root        CA private key (keep secret)
         /etc/audiodrop/ca.pem    0644 root:root        CA certificate (public)
         /etc/audiodrop/server.key 0640 root:audiodrop  server private key
         /etc/audiodrop/server.pem 0644 root:audiodrop  server certificate (398 days)
         /etc/audiodrop/token.key 0640 root:audiodrop   token HMAC key (32 random bytes)
         /etc/audiodrop/server.json 0640 root:audiodrop configuration
       The server certificate SANs contain every --host value plus
       127.0.0.1, ::1 and localhost (for a local agent).
    6. Installs /etc/systemd/system/audiodrop-server.service and runs
       systemctl enable + restart.
    7. Prints firewall examples and an invite example. It does NOT create any
       invite code by default (tokens must not end up in install logs).

  If /etc/audiodrop/ca.key already exists, install.sh keeps the existing CA,
  certificates and token key and only updates binaries/units (upgrade path).
  --host and --port only feed "init" on a first install; on an upgrade they are
  ignored (server.json keeps its listen port) and the installer prints the port
  actually configured in server.json.

Firewall
--------
  Only the single TCP port used by the relay (default 443) needs to be open.
  No UDP ports, no port ranges, no other LAN ports. Examples:

    ufw:       sudo ufw allow 443/tcp
    firewalld: sudo firewall-cmd --permanent --add-port=443/tcp && sudo firewall-cmd --reload
    nftables:  sudo nft add rule inet filter input tcp dport 443 accept

  Replace 443 with your --port if different.

Invite codes
------------
  Every client needs an invite code. Generate one per client identity:

    sudo /opt/audiodrop/bin/audiodrop-server invite \
        --dir /etc/audiodrop --room home --id my-phone --pub --sub

  Options:
    --room ROOM    logical room name (rooms are created on first use)
    --id ID        unique identity inside the room (a newer connection with
                   the same room+identity replaces the older one)
    --pub          allow publishing audio
    --sub          allow subscribing/recording (at least one of --pub/--sub)
    --days N       token validity in days (default 180)
    --host HOST    override the host written into the invite (default:
                   public_host from server.json)
    --port PORT    override the port written into the invite (default:
                   public_port from server.json)

  The command prints the room, identity, grants, expiry, server address, the
  CA SHA-256 fingerprint (colon separated) and the invite code on its own line
  (starts with "AD1."). Paste the whole AD1... line into AudioDrop's
  "import invite" field. Treat invite codes like passwords: anyone holding one
  can use that room/identity with the granted roles until it expires.

  The invite embeds the server address, the CA certificate (public) and a
  signed token. Clients verify the server certificate against that CA and the
  connected host name/IP, so public CAs and the system trust store are not
  used for relay connections.

Changing the public IP / adding a DNS name (reissue-cert)
---------------------------------------------------------
  Uses the same CA to sign a new server certificate:

    sudo /opt/audiodrop/bin/audiodrop-server reissue-cert \
        --dir /etc/audiodrop --host 198.51.100.20 --host relay.example.com
    sudo systemctl restart audiodrop-server

  Clients that already trust the CA keep working; new invites should be
  generated so clients connect to an address covered by the certificate.
  Reissue before the 398-day server certificate expires as well.

Rotating the token key (revoke all invites)
-------------------------------------------
  If an invite leaks or a device is lost:

    sudo /opt/audiodrop/bin/audiodrop-server rotate-token-key --dir /etc/audiodrop
    sudo systemctl restart audiodrop-server

  All previously issued invites stop working immediately after the restart;
  issue new invites for every client. serve reads certificates, token.key and
  server.json only at startup, so always restart after init/reissue/rotate.

Server configuration (/etc/audiodrop/server.json)
-------------------------------------------------
  {
    "listen": ":443",
    "public_host": "203.0.113.10",
    "public_port": 443,
    "cert_file": "/etc/audiodrop/server.pem",
    "key_file": "/etc/audiodrop/server.key",
    "token_key_file": "/etc/audiodrop/token.key",
    "limits": {
      "max_clients": 64,
      "max_rooms": 64,
      "max_clients_per_room": 16,
      "max_publishers_per_room": 8,
      "max_streams_per_room": 16,
      "max_streams_per_client": 2,
      "max_subs_per_client": 16
    }
  }

  Missing or zero limits fall back to the defaults shown above. Changing
  server.json requires: sudo systemctl restart audiodrop-server.

Optional agent: audiodrop-agent (SERVER_AUDIO)
----------------------------------------------
  audiodrop-agent joins a room like any other client and can:
    * publish audio sources without a sound card:
        tone   built-in sine wave (freq_hz, channels 1|2)
        wav48  48 kHz / 16-bit PCM WAV file, mono or stereo, optional loop
        exec   run a command and read raw s16le / 48 kHz PCM from stdout
               (cat of a FIFO, parec, pw-record, arecord, ffmpeg, TTS, ...)
      Each source supports gain (0..2, default 1.0), frame_ms (10 or 20,
      default 10) and bitrate_bps (6000..256000, default 96000).
    * record subscribed streams: one Ogg Opus (.opus) file per publisher in
      /var/lib/audiodrop/recordings (raw Opus packets, no re-encode, playable
      in VLC/ffmpeg/Chrome). "streams": ["*"] records every other publisher;
      a list of names records matching label, identity or source_kind
      (including the agent's own streams when named explicitly).

  The agent binary is only included in packages built on Linux with libopus
  development headers (cgo). It is NOT enabled by default:

    1. Create an agent invite (grant pub and/or sub as needed):
         sudo /opt/audiodrop/bin/audiodrop-server invite --dir /etc/audiodrop \
             --room home --id server-agent --pub --sub
    2. Write /etc/audiodrop/agent.json (0640 root:audiodrop), for example:
         {
           "server": "203.0.113.10:443",
           "ca_file": "/etc/audiodrop/ca.pem",
           "invite": "AD1....",
           "publish": [
             {"label": "tone", "source": "tone", "freq_hz": 440, "channels": 2},
             {"label": "music", "source": "wav48", "path": "/srv/music/hello.wav", "loop": true, "gain": 1.0},
             {"label": "announce", "source": "exec", "cmd": ["cat", "/run/audiodrop/announce.pcm"], "channels": 1}
           ],
           "record": {"enabled": false, "dir": "/var/lib/audiodrop/recordings", "streams": ["*"]}
         }
       "server" and "ca_file" are optional overrides: by default the agent
       uses the host/port and CA embedded in the invite. "channels" for exec
       defaults to 1 (set 2 for stereo sources such as parec/arecord).
       The recordings directory is created with mode 0700 on first start.
    3. Enable and watch the logs:
         sudo systemctl enable --now audiodrop-agent
         sudo journalctl -u audiodrop-agent -f

  Notes:
    * The agent reconnects with exponential backoff (0.5/1/2/4/8 s, +/-20%)
      and re-publishes/re-subscribes automatically.
    * A permanent server rejection (bad/expired token, REPLACED, FORBIDDEN,
      UNSUPPORTED) stops the agent instead of retrying; it exits with status
      78 and the unit's RestartPreventExitStatus=78 keeps systemd from
      restarting it in a loop.
    * When a finite source ends (wav48 without "loop", or an exec command
      exiting), the agent unpublishes that stream and stays connected.
    * Recordings are finalized (Ogg EOS page written) when a publisher leaves
      the room or the agent stops.
    * Virtual sound card sources are just exec commands; for example:
        PulseAudio/PipeWire:
          pactl load-module module-null-sink sink_name=audiodrop
          cmd: ["parec","--raw","--format=s16le","--rate=48000","--channels=2","--device=audiodrop.monitor"]
        ALSA snd-aloop:
          cmd: ["arecord","-D","hw:Loopback,1,0","-f","S16_LE","-r","48000","-c","2","-t","raw"]

Upgrade
-------
  Unzip the new package and run its scripts/install.sh with the same --host
  (existing /etc/audiodrop files are kept), or replace the binaries under
  /opt/audiodrop/bin and run:
    sudo systemctl restart audiodrop-server
    sudo systemctl restart audiodrop-agent   # if used
  Configuration, certificates and token key stay unchanged.

Uninstall
---------
  sudo ./scripts/uninstall.sh            # removes units and /opt/audiodrop
                                         # keeps /etc/audiodrop and /var/lib/audiodrop
  sudo ./scripts/uninstall.sh --purge    # also removes config, recordings,
                                         # and the audiodrop user/group
  sudo ./scripts/uninstall.sh --dir DIR  # if install.sh used a custom --dir DIR

Troubleshooting
---------------
  * Service state and logs:
      systemctl status audiodrop-server --no-pager
      journalctl -u audiodrop-server -n 100 --no-pager
  * Listening socket:
      ss -ltnp | grep audiodrop
  * Clients cannot connect:
      - Is the TCP port open in the host firewall AND the cloud provider's
        security group / network firewall?
      - Does the invite's host match a SAN in the server certificate?
        Reissue the certificate with that IP/DNS name and generate a new
        invite (or pass --host to invite).
      - Is the client clock correct? Tokens expire after --days and are
        checked against the server clock.
      - Was the invite generated BEFORE the last rotate-token-key? Those
        invites are invalid; generate new ones.
  * TLS errors mentioning certificate/authority: the client must import the
    invite generated by THIS server; invites from another server carry a
    different CA.
  * Port 443 already in use (nginx, web server, ...): choose another port
    with install.sh --port <port> and put that port in the invite (the
    invite defaults to public_port from server.json) or place a TCP/SNI
    passthrough proxy in front.
  * "rate limit"/"limit" log lines: a configured limit was reached; see
    "limits" in server.json.
  * Agent exits with "built without libopus": the agent must be built on a
    Linux host with libopus dev headers (pkg-config opus). The server does
    not need libopus.
  * Agent publishes nothing: check that the invite grants pub (and sub for
    recording), that "source" is tone/wav48/exec, and check journalctl for
    "publish rejected by server" messages (e.g. LIMIT_EXCEEDED or FORBIDDEN).

Security checklist
------------------
  [ ] ca.key remains root-only on the server (0600) and is never copied to
      clients or included in backups you share.
  [ ] Only the relay TCP port is exposed publicly; SSH is restricted.
  [ ] Invite codes are distributed like passwords; revoke by rotating
      token.key and restarting the server.
  [ ] server.json limits match your expected room sizes.
  [ ] Keep the system clock accurate; tokens and certificates depend on it.
  [ ] Journald logs contain masked identities and no tokens or audio.
