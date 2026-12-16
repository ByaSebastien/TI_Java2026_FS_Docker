# Étape 2 — Se connecter et sécuriser le VPS

**Objectif** : se connecter au VPS **uniquement avec une clé SSH**, depuis plusieurs PC, avec un
pare-feu, une protection anti-bruteforce et des mises à jour de sécurité automatiques.

> Testé sur un VPS **LWS en Debian 12 (bookworm)**, depuis Windows 11. Fonctionne aussi en Debian 13.

**Rien à installer sur le PC** : Windows 11 contient déjà le client SSH (`ssh`, `scp`, `ssh-keygen`, `ssh-add`).

---

## Avant de commencer : les règles d'or

1. 🔴 **Ne ferme jamais une session SSH ouverte** après avoir modifié la config SSH ou le pare-feu,
   tant que tu n'as pas vérifié **dans un nouvel onglet** que tu peux toujours te connecter.
2. Sur le PC, utilise **PowerShell** (la ligne commence par `PS C:\...>`), pas l'Invite de commandes
   (`C:\...>`). Les commandes de ce guide sont écrites pour PowerShell.
   - Dans un onglet cmd, tape `powershell` pour basculer.
   - Pour que ce soit le défaut : Terminal → flèche **˅** → **Paramètres** → **Profil par défaut** → **Windows PowerShell**.
3. Dans les chemins Windows, ce guide utilise des **`/`** (`"$env:USERPROFILE/.ssh/..."`) : les `\`
   se perdent facilement au copier-coller, et Windows accepte les deux.
4. En cas de blocage total : le panneau de l'hébergeur (LWS) propose une **console web** qui
   fonctionne même sans SSH.

### Valeurs utilisées

| Clé | Exemple dans ce guide |
|---|---|
| IP du VPS | `<ip-vps>` (donnée par l'hébergeur) |
| Utilisateur personnel | `seb` |
| Raccourci SSH | `vps` |

Les blocs `powershell` se lancent sur **le PC**, les blocs `bash` **sur le VPS**.

---

## 2.1 Vérifier que SSH est présent (PC)

```powershell
ssh -V
```

Doit afficher `OpenSSH_for_Windows_...`.

Récupère dans le mail ou l'espace client de l'hébergeur : **IP**, **utilisateur** (souvent `root`), **mot de passe**.

## 2.2 Première connexion en root (PC → VPS)

```powershell
ssh root@<ip-vps>
```

- `Are you sure you want to continue connecting?` → `yes` (le PC mémorise l'empreinte du serveur).
- Le mot de passe **ne s'affiche pas** pendant la saisie. Pour coller : **clic droit**.
- Connecté, l'invite devient `root@vps...:~#`.

## 2.3 Vérifier le système et le mettre à jour (VPS, en root)

```bash
cat /etc/os-release | head -3
apt update && apt full-upgrade -y
```

Si un écran bleu pose une question sur un fichier de configuration : garde le choix par défaut (Entrée).

## 2.4 Créer son utilisateur personnel (VPS, en root)

Travailler en root est risqué, et c'est le compte que les robots attaquent. On crée un utilisateur
qui deviendra administrateur à la demande avec `sudo`.

```bash
apt install -y sudo
adduser seb
usermod -aG sudo seb
groups seb
```

- `adduser` demande un **mot de passe** (différent de celui de root) : il servira pour `sudo`.
  Les questions suivantes (Full Name…) : Entrée pour laisser vide.
- `groups seb` doit afficher `seb : seb sudo users`.

👉 **Garde cette session root ouverte** jusqu'à l'étape 2.9.

## 2.5 Créer la clé SSH du PC (PC)

Une clé SSH = deux fichiers :
- la **clé privée** (`id_ed25519`) : reste sur le PC, **ne se partage et ne se copie jamais** ;
- la **clé publique** (`id_ed25519.pub`) : se dépose sur le serveur, c'est la « serrure ».

👉 **Une clé par PC.** Pour un deuxième PC, on recommence à partir d'ici sur ce PC-là (voir 2.10).

Ouvre un **nouvel onglet** PowerShell (le `+` du Terminal) — l'autre onglet reste connecté au VPS.

Vérifie si une clé existe déjà :

```powershell
Test-Path "$env:USERPROFILE/.ssh/id_ed25519"
```

- `True` → une clé existe : **ne pas la recréer** (elle sert peut-être ailleurs, ex. GitHub). Passe à 2.6.
- `False` → crée-la :

```powershell
ssh-keygen -t ed25519 -C "pc-perso"
```

- Emplacement : Entrée (défaut).
- **Passphrase** : à choisir. C'est le mot de passe de la clé : si le PC est volé, la clé est inutilisable.

Vérifie :

```powershell
Get-ChildItem "$env:USERPROFILE/.ssh"
```

Doit montrer `id_ed25519` et `id_ed25519.pub`.

## 2.6 Déposer la clé publique sur le VPS (PC)

```powershell
Get-Content "$env:USERPROFILE/.ssh/id_ed25519.pub" | ssh seb@<ip-vps> "mkdir -p ~/.ssh && chmod 700 ~/.ssh && cat >> ~/.ssh/authorized_keys && chmod 600 ~/.ssh/authorized_keys"
```

Demande le **mot de passe de `seb`**. Si tout va bien, la commande ne répond **rien**.

> Si le mot de passe est refusé (`Permission denied (publickey)`), l'hébergeur a déjà désactivé les
> mots de passe. Depuis la session root : `mkdir -p /home/seb/.ssh && nano /home/seb/.ssh/authorized_keys`,
> colle le contenu du `.pub` (affiché par `Get-Content "$env:USERPROFILE/.ssh/id_ed25519.pub"`), puis
> `chown -R seb:seb /home/seb/.ssh && chmod 700 /home/seb/.ssh && chmod 600 /home/seb/.ssh/authorized_keys`.

## 2.7 Créer le raccourci `ssh vps` (PC)

```powershell
notepad "$env:USERPROFILE/.ssh/config"
```

Si le Bloc-notes propose de créer le fichier : **Oui**. Contenu :

```
Host vps
    HostName <ip-vps>
    User seb
    IdentityFile ~/.ssh/id_ed25519
```

`Ctrl+S`, ferme. Vérifie que le fichier s'appelle bien `config` et **pas** `config.txt` :

```powershell
Get-ChildItem "$env:USERPROFILE/.ssh"
```

Si besoin :

```powershell
Rename-Item "$env:USERPROFILE/.ssh/config.txt" config
```

Test — l'option **interdit le mot de passe**, pour prouver que c'est bien la clé qui connecte :

```powershell
ssh -o PasswordAuthentication=no vps
```

- ✅ Arrivée sur `seb@vps...:~$` (après la passphrase de la clé). Le `$` final = utilisateur normal, `#` = root.
- ❌ `Permission denied (publickey)` → la clé n'est pas déposée, refaire 2.6.

Test de `sudo` :

```bash
sudo whoami
```

Demande le mot de passe de `seb`, doit répondre `root`.

## 2.8 Ne taper la passphrase qu'une fois : l'agent SSH (PC, facultatif)

L'agent garde la clé déverrouillée en mémoire. Dans un PowerShell **en administrateur**
(touche Windows → `PowerShell` → clic droit → *Exécuter en tant qu'administrateur*) :

```powershell
Set-Service ssh-agent -StartupType Automatic
Start-Service ssh-agent
```

Puis dans un PowerShell normal :

```powershell
ssh-add "$env:USERPROFILE/.ssh/id_ed25519"
```

Passphrase une dernière fois → `Identity added`. Désormais `ssh vps` connecte sans rien demander.

> ⚠️ Tant que la session Windows est ouverte, quiconque utilise le PC peut se connecter au VPS :
> verrouille ton PC (`Windows + L`) quand tu t'absentes.

## 2.9 Interdire la connexion en root (VPS, en seb)

```bash
ls /etc/ssh/sshd_config.d/
sudo nano /etc/ssh/sshd_config.d/01-hardening.conf
```

Contenu (pour l'instant, **on garde les mots de passe** pour pouvoir ajouter d'autres PC) :

```
PermitRootLogin no
MaxAuthTries 3
```

Dans `nano` : enregistrer = **`Ctrl+O`** puis **Entrée**, quitter = **`Ctrl+X`**.

> Le préfixe `01-` compte : pour SSH, **la première valeur lue gagne** et les fichiers sont lus par
> ordre alphabétique. Un éventuel `50-cloud-init.conf` contenant `PasswordAuthentication yes`
> l'emporterait sur un fichier `99-…`. D'où le `ls` avant.

```bash
sudo sshd -t && sudo systemctl restart ssh
sudo sshd -T | grep -Ei "^(permitrootlogin|maxauthtries)"
```

Doit afficher `permitrootlogin no` et `maxauthtries 3`.

🔴 Dans un **nouvel onglet** sur le PC :
- `ssh vps` → doit fonctionner ✅
- `ssh root@<ip-vps>` → doit être refusé ❌ (`Permission denied`)

La session root de l'étape 2.2 peut maintenant être fermée.

## 2.10 Ajouter un deuxième PC (ex. PC boulot)

À faire **sur le deuxième PC**, tant que les mots de passe sont encore autorisés :

1. Ouvrir **PowerShell**, puis vérifier s'il y a déjà une clé :
   ```powershell
   Test-Path "$env:USERPROFILE/.ssh/id_ed25519"
   ```
2. Si `False`, créer la clé :
   ```powershell
   ssh-keygen -t ed25519 -C "pc-boulot"
   ```
3. Déposer la clé (avec le mot de passe de `seb`) :
   ```powershell
   Get-Content "$env:USERPROFILE/.ssh/id_ed25519.pub" | ssh seb@<ip-vps> "cat >> ~/.ssh/authorized_keys"
   ```
4. Créer le même fichier `config` qu'en **2.7**.
5. Facultatif : l'agent SSH comme en **2.8**.
6. Tester :
   ```powershell
   ssh -o PasswordAuthentication=no vps
   ```

> 💡 Sur un réseau d'entreprise ou de centre de formation, le port 22 sortant est parfois bloqué.
> Test : `Test-NetConnection <ip-vps> -Port 22` → `TcpTestSucceeded : True` attendu.
> Si `False` : partage de connexion du téléphone, ou console web de l'hébergeur.

## 2.11 Pare-feu UFW (VPS)

Seuls trois ports restent ouverts : **22** (SSH), **80** et **443** (web, pour Traefik).

```bash
sudo apt install -y ufw
sudo ufw default deny incoming
sudo ufw default allow outgoing
sudo ufw allow OpenSSH
sudo ufw allow 80/tcp
sudo ufw allow 443/tcp
sudo ufw enable
sudo ufw status verbose
```

⚠️ **L'ordre compte** : SSH est autorisé **avant** `ufw enable`, sinon on se coupe soi-même.
`ufw enable` prévient d'une coupure possible : `y`.

Résultat attendu : `Status: active` et `22/tcp (OpenSSH)`, `80/tcp`, `443/tcp` en `ALLOW IN` (+ versions `v6`).

🔴 Vérifie `ssh vps` dans un nouvel onglet.

> ⚠️ **À savoir (et à expliquer aux stagiaires)** : Docker écrit ses propres règles et **contourne UFW**
> pour les ports publiés (`ports:` dans un compose). Un `ports: 5432:5432` serait ouvert sur Internet
> **même si UFW le bloque**. C'est pour ça que, dans notre architecture, **seul Traefik publie des ports**.

## 2.12 Fail2ban : bannir les robots (VPS)

Après 5 échecs de connexion en 10 minutes, l'IP est bannie pendant 1 heure.

```bash
sudo apt install -y fail2ban python3-systemd
sudo nano /etc/fail2ban/jail.local
```

```ini
[DEFAULT]
bantime  = 1h
findtime = 10m
maxretry = 5
backend  = systemd

[sshd]
enabled = true
```

> `backend = systemd` est indispensable sur Debian 12/13 : il n'y a plus de `/var/log/auth.log`
> par défaut, fail2ban doit lire le journal systemd.

```bash
sudo systemctl enable fail2ban
sudo systemctl restart fail2ban
sudo fail2ban-client status sshd
```

> 📊 Constaté sur notre VPS : **192 tentatives échouées** et une IP déjà bannie quelques minutes
> après la mise en ligne. Excellent exemple à montrer aux stagiaires : un serveur exposé sur Internet
> est attaqué **immédiatement**, par des robots.

Pour débannir une IP (si c'est la tienne) : `sudo fail2ban-client set sshd unbanip <ip>`.

## 2.13 Fuseau horaire et mises à jour automatiques (VPS)

```bash
sudo timedatectl set-timezone Europe/Brussels
date
sudo apt install -y unattended-upgrades
sudo dpkg-reconfigure -plow unattended-upgrades
```

Dans l'écran bleu : **Oui**. Vérification :

```bash
cat /etc/apt/apt.conf.d/20auto-upgrades
```

Doit contenir `Update-Package-Lists "1";` et `Unattended-Upgrade "1";`.

## 2.14 Interdire complètement les mots de passe (VPS)

⚠️ **Seulement quand tous les PC qui doivent se connecter ont déposé leur clé** (2.10).

Vérifie les clés enregistrées — une ligne `ssh-ed25519` par PC :

```bash
cat ~/.ssh/authorized_keys
```

```bash
sudo nano /etc/ssh/sshd_config.d/01-hardening.conf
```

Nouveau contenu :

```
PermitRootLogin no
PasswordAuthentication no
KbdInteractiveAuthentication no
PubkeyAuthentication yes
MaxAuthTries 3
```

```bash
sudo sshd -t && sudo systemctl restart ssh
sudo sshd -T | grep -Ei "^(permitrootlogin|passwordauthentication|kbdinteractiveauthentication)"
```

Les trois lignes doivent finir par `no`.

🔴 Sans fermer la session, sur **chaque PC** :
- `ssh vps` → fonctionne ✅
- `ssh -o PubkeyAuthentication=no seb@<ip-vps>` → `Permission denied (publickey)` immédiatement ❌

Le mot de passe de `seb` ne sert plus qu'à `sudo`, une fois connecté.

## 2.15 (Optionnel) Swap de 2 Go

Utile sur un VPS de 4 Go pour encaisser les pics mémoire (démarrage de Spring…) :

```bash
sudo fallocate -l 2G /swapfile
sudo chmod 600 /swapfile
sudo mkswap /swapfile
sudo swapon /swapfile
echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab
echo 'vm.swappiness=10' | sudo tee /etc/sysctl.d/99-swappiness.conf
sudo sysctl --system
free -h
```

---

## 🛠️ Problèmes rencontrés et solutions

| Symptôme | Cause | Solution |
|---|---|---|
| `'Test-Path' is not recognized as an internal or external command` | On est dans **cmd**, pas PowerShell | Taper `powershell`, ou changer le profil par défaut du Terminal |
| `Cannot bind argument to parameter 'Path' because it is null` | Le `\` a disparu : `$env:USERPROFILE.ssh` | Écrire `"$env:USERPROFILE/.ssh/..."` avec des `/` et des guillemets |
| `\id_ed25519: No such file or directory` avec `ssh-add` | Même cause | Idem |
| `ssh: Could not resolve hostname vps` | Pas de fichier `config` sur ce PC, ou il s'appelle `config.txt` | Refaire 2.7 |
| `Error connecting to agent` | Service `ssh-agent` arrêté | 2.8 (PowerShell administrateur) |
| Demande la « passphrase » à chaque connexion | Normal : c'est le mot de passe de la clé | Agent SSH (2.8) |
| `Connection timed out` | Mauvaise IP, VPS pas prêt, ou port 22 bloqué par le réseau | Vérifier l'IP, `Test-NetConnection <ip-vps> -Port 22` |
| `REMOTE HOST IDENTIFICATION HAS CHANGED` | Le VPS a été réinstallé | `ssh-keygen -R <ip-vps>` puis reconnecter |
| Bloqué dehors | Erreur de config SSH ou pare-feu | Console web de l'hébergeur |

## ✅ Checklist

- [ ] Utilisateur `seb` avec `sudo`
- [ ] Une clé SSH par PC, déposées dans `authorized_keys`
- [ ] Raccourci `ssh vps` sur chaque PC
- [ ] Connexion root refusée
- [ ] Connexion par mot de passe refusée
- [ ] UFW actif : 22, 80, 443 uniquement
- [ ] Fail2ban actif sur `sshd`
- [ ] Fuseau horaire `Europe/Brussels`
- [ ] Mises à jour de sécurité automatiques

L'utilisateur `deploy` dédié à GitHub Actions sera créé à l'[étape 6](06-github-actions.md).
