# Étape 2 — Se connecter et sécuriser le VPS

**Objectif** : se connecter au VPS **uniquement avec une clé SSH**, depuis plusieurs PC, derrière
un pare-feu, avec une protection contre les attaques par force brute et des mises à jour de
sécurité automatiques.

> Testé sur un VPS **LWS en Debian 12 (bookworm)**, depuis Windows 11. Fonctionne aussi en Debian 13.

**Rien à installer sur le PC** : Windows 11 contient déjà le client OpenSSH (`ssh`, `scp`,
`ssh-keygen`, `ssh-add`).

### Pourquoi sécuriser avant tout le reste ?

Dès qu'un serveur a une IP publique, des robots le scannent et essaient des mots de passe en boucle,
24 h sur 24. Avant d'y installer quoi que ce soit (Docker, l'appli, la base de données), on ferme
donc les portes inutiles et on renforce la seule porte d'entrée : SSH.

```
                 Internet (robots, scanners…)
                            │
                            ▼
                ┌───────────────────────┐
                │  UFW : 22, 80, 443    │  ← tout le reste est refusé
                └───────────┬───────────┘
                            │ port 22
                ┌───────────▼───────────┐
                │ fail2ban              │  ← bannit les IP qui échouent trop
                ├───────────────────────┤
                │ sshd                  │  ← clé obligatoire, root interdit
                └───────────┬───────────┘
                            ▼
                    utilisateur seb ──sudo──► root
```

---

## Avant de commencer

### Où taper les commandes

- **Sur le PC Windows : dans PowerShell.** Pour l'ouvrir : touche **Windows** → tape `PowerShell`
  → **Entrée** (ou ouvre le **Terminal** Windows, onglet PowerShell). L'invite commence par
  `PS C:\...>`. Toutes les commandes PC de ce guide sont écrites pour PowerShell.
  - Pour que le Terminal ouvre toujours PowerShell : flèche **˅** → **Paramètres** →
    **Profil par défaut** → **Windows PowerShell**.
- **Sur le VPS : connecté en SSH.** Au début en `root`, puis avec ton utilisateur (`ssh vps`).

Les blocs `powershell` se lancent **sur le PC**, les blocs `bash` **sur le VPS**.

### Convention pour les chemins Windows

Ce guide écrit les chemins Windows **entre guillemets et avec des `/`** :
`"$env:USERPROFILE/.ssh/..."`.
- `$env:USERPROFILE` est la variable PowerShell qui contient ton dossier personnel
  (`C:\Users\<toi>`).
- Windows accepte indifféremment `/` et `\` ; le `/` se copie-colle sans surprise et ressemble aux
  chemins Linux du VPS.
- Les guillemets gardent le chemin en un seul morceau, même s'il contient des espaces.

### Les règles d'or

1. 🔴 **Ne ferme jamais une session SSH ouverte** après avoir modifié la config SSH ou le pare-feu,
   tant que tu n'as pas vérifié **dans un nouvel onglet** que tu peux toujours te connecter.
   La session ouverte est ta corde de rappel : elle reste active même si la nouvelle config refuse
   les nouvelles connexions.
2. Le panneau de l'hébergeur (LWS) propose une **console web** qui donne accès au VPS sans passer par
   SSH. C'est le filet de sécurité ultime : bon à savoir qu'il existe.

### Valeurs utilisées

| Clé | Exemple dans ce guide |
|---|---|
| IP du VPS | `<ip-vps>` (donnée par l'hébergeur) |
| Utilisateur personnel | `seb` |
| Raccourci SSH | `vps` |

---

## 2.1 Vérifier que SSH est présent (PC)

**Objectif** : confirmer que le client SSH de Windows est disponible.

Dans PowerShell sur ton PC :

```powershell
ssh -V
```

`-V` affiche la version du client SSH.

**Résultat attendu** : `OpenSSH_for_Windows_...`.

Récupère ensuite dans le mail ou l'espace client de l'hébergeur : **IP**, **utilisateur**
(souvent `root`), **mot de passe**.

## 2.2 Première connexion en root (PC → VPS)

**Objectif** : ouvrir une première session sur le VPS avec les accès fournis par l'hébergeur.

**Pourquoi** : au départ, le seul compte qui existe est `root`, protégé par un mot de passe. On s'en
sert une seule fois pour préparer un accès plus sûr, puis on le fermera.

Dans PowerShell sur ton PC :

```powershell
ssh root@<ip-vps>
```

| Élément | Rôle |
|---|---|
| `root` | l'utilisateur avec lequel on se connecte |
| `@<ip-vps>` | l'adresse du serveur |

À la première connexion :
- SSH affiche l'**empreinte** du serveur et demande `Are you sure you want to continue connecting?`
  → `yes`. Le PC l'enregistre dans `~/.ssh/known_hosts` : aux connexions suivantes, il vérifiera
  qu'il parle bien au même serveur (protection contre l'usurpation).
- Le mot de passe **ne s'affiche pas** pendant la saisie (aucune étoile) : c'est voulu. Pour coller,
  **clic droit**.

**Résultat attendu** : l'invite devient `root@vps...:~#`. Le `#` final indique qu'on est root.

## 2.3 Vérifier le système et le mettre à jour (VPS, en root)

**Objectif** : savoir sur quelle distribution on travaille et partir d'un système à jour.

**Pourquoi** : l'image installée par l'hébergeur date souvent de plusieurs semaines. On applique les
correctifs de sécurité avant d'exposer quoi que ce soit.

```bash
cat /etc/os-release | head -3
```

Affiche les 3 premières lignes du fichier d'identification du système. **Résultat attendu** :
`Debian GNU/Linux 12 (bookworm)`.

```bash
apt update && apt full-upgrade -y
```

| Élément | Rôle |
|---|---|
| `apt update` | télécharge la liste à jour des paquets disponibles (n'installe rien) |
| `&&` | lance la commande suivante seulement si la première a réussi |
| `apt full-upgrade` | installe toutes les mises à jour, y compris celles qui ajoutent ou retirent des dépendances |
| `-y` | répond « oui » automatiquement à la confirmation |

Pendant la mise à jour, un écran bleu peut demander quoi faire d'un fichier de configuration :
garde le choix par défaut (**Entrée**), qui conserve la configuration de l'hébergeur.

## 2.4 Créer son utilisateur personnel (VPS, en root)

**Objectif** : créer `seb`, un utilisateur normal qui peut devenir administrateur à la demande.

**Pourquoi** :
- `root` a tous les droits en permanence : une faute de frappe peut casser le système, sans
  garde-fou.
- `root` existe sur **tous** les serveurs Linux : c'est le nom que les robots essaient en premier.
  Un utilisateur personnel les oblige à deviner aussi le nom.
- Avec `sudo`, on n'utilise les droits d'administration **que** pour les commandes qui en ont besoin,
  et chaque usage est journalisé.

```bash
apt install -y sudo
```

Installe `sudo` (certaines images minimales ne l'ont pas).

```bash
adduser seb
```

Crée l'utilisateur, son dossier `/home/seb` et demande un **mot de passe** (différent de celui de
root). Ce mot de passe servira à confirmer chaque `sudo`. Les questions suivantes (Full Name…) :
**Entrée** pour laisser vide.

```bash
usermod -aG sudo seb
```

| Élément | Rôle |
|---|---|
| `usermod` | modifie un utilisateur existant |
| `-a` | **ajoute** (*append*) le groupe sans retirer les autres |
| `-G sudo` | le groupe `sudo` : sur Debian, ses membres peuvent utiliser `sudo` |

```bash
groups seb
```

**Résultat attendu** : `seb : seb sudo users`.

👉 **Garde cette session root ouverte** jusqu'à l'étape 2.9 : c'est ta corde de rappel.

## 2.5 Créer la clé SSH du PC (PC)

**Objectif** : générer une paire de clés qui remplacera le mot de passe pour se connecter.

**Pourquoi** : un mot de passe peut être deviné ou essayé en boucle. Une clé ed25519 est impossible à
deviner, et elle ne transite jamais sur le réseau.

Une clé SSH, ce sont **deux fichiers** :

```
     PC                                   VPS
┌─────────────────────┐           ┌──────────────────────────────┐
│ id_ed25519          │           │ ~/.ssh/authorized_keys       │
│  (clé PRIVÉE)       │  prouve   │  id_ed25519.pub du PC perso  │
│  reste ici, secrète │ ────────► │  id_ed25519.pub du PC boulot │
│ id_ed25519.pub      │           │  (clés PUBLIQUES = serrures) │
│  (clé publique)     │           └──────────────────────────────┘
└─────────────────────┘
```

- la **clé privée** (`id_ed25519`) reste sur le PC : elle **ne se partage et ne se copie jamais** ;
- la **clé publique** (`id_ed25519.pub`) se dépose sur le serveur. Elle joue le rôle de la serrure :
  la connaître ne permet pas d'ouvrir.

À la connexion, le serveur envoie un défi que seule la clé privée peut signer. La clé privée ne
quitte donc jamais le PC.

👉 **Une clé par PC.** Chaque PC a sa propre paire ; on dépose chaque clé publique sur le VPS. Si un
PC est perdu, on retire sa ligne sur le serveur sans toucher aux autres (voir 2.10 pour le 2e PC).

Ouvre un **nouvel onglet** PowerShell (le `+` du Terminal) : l'autre onglet reste connecté au VPS.

**Vérifie d'abord si une clé existe déjà** :

```powershell
Test-Path "$env:USERPROFILE/.ssh/id_ed25519"
```

`Test-Path` répond `True` si le fichier existe, `False` sinon.

- `True` → une clé existe déjà : **on la réutilise** (elle sert peut-être ailleurs, par exemple pour
  GitHub ; la recréer l'écraserait). Passe à 2.6.
- `False` → crée-la :

```powershell
ssh-keygen -t ed25519 -C "pc-perso"
```

| Élément | Rôle |
|---|---|
| `ssh-keygen` | l'outil qui génère les paires de clés |
| `-t ed25519` | l'algorithme : moderne, rapide, clés courtes et très sûres |
| `-C "pc-perso"` | un commentaire ajouté à la fin de la clé publique, pour savoir sur le serveur à quel PC elle appartient |

Questions posées :
- **Emplacement** : **Entrée** (défaut `C:\Users\<toi>\.ssh\id_ed25519`).
- **Passphrase** : choisis-en une. C'est le mot de passe **de la clé** : le fichier privé est chiffré
  avec. Si le PC est volé, la clé seule est inutilisable. On verra en 2.8 comment ne la taper qu'une
  fois.

```powershell
Get-ChildItem "$env:USERPROFILE/.ssh"
```

**Résultat attendu** : `id_ed25519` et `id_ed25519.pub`.

## 2.6 Déposer la clé publique sur le VPS (PC)

**Objectif** : ajouter la clé publique du PC dans la liste des clés autorisées de `seb`.

**Pourquoi** : SSH accepte une connexion par clé si la clé publique figure dans
`~/.ssh/authorized_keys` de l'utilisateur visé. Tant que les mots de passe sont autorisés, on peut
la déposer en une seule commande, avec le mot de passe de `seb`.

Dans PowerShell sur ton PC :

```powershell
Get-Content "$env:USERPROFILE/.ssh/id_ed25519.pub" | ssh seb@<ip-vps> "mkdir -p ~/.ssh && chmod 700 ~/.ssh && cat >> ~/.ssh/authorized_keys && chmod 600 ~/.ssh/authorized_keys"
```

La commande se lit en deux moitiés reliées par le `|` (*pipe*) : la sortie de la première devient
l'entrée de la seconde.

| Élément | Où | Rôle |
|---|---|---|
| `Get-Content "...id_ed25519.pub"` | PC | lit la clé **publique** |
| `\|` | | l'envoie à la commande suivante |
| `ssh seb@<ip-vps> "..."` | PC → VPS | se connecte en `seb` et exécute la commande entre guillemets sur le VPS |
| `mkdir -p ~/.ssh` | VPS | crée le dossier `.ssh` s'il n'existe pas (`-p` : pas d'erreur s'il existe) |
| `chmod 700 ~/.ssh` | VPS | dossier accessible par `seb` seul |
| `cat >> ~/.ssh/authorized_keys` | VPS | **ajoute** (`>>`, sans écraser) la clé reçue à la fin du fichier |
| `chmod 600 ~/.ssh/authorized_keys` | VPS | fichier lisible et modifiable par `seb` seul |

> 💡 À retenir : SSH est exigeant sur les droits. Si `.ssh` ou `authorized_keys` étaient lisibles par
> d'autres utilisateurs, le serveur ignorerait la clé. Les `chmod` garantissent les bons droits.

La commande demande le **mot de passe de `seb`**.

**Résultat attendu** : aucune sortie. Pas de message = la clé est ajoutée.

## 2.7 Créer le raccourci `ssh vps` (PC)

**Objectif** : taper `ssh vps` au lieu de `ssh seb@<ip-vps>` avec la bonne clé.

**Pourquoi** : le fichier `~/.ssh/config` mémorise, pour un nom court, l'adresse, l'utilisateur et
la clé à utiliser. Tous les outils SSH (`ssh`, `scp`…) le lisent automatiquement.

On crée ce fichier avec le Bloc-notes. Dans PowerShell sur ton PC :

```powershell
notepad "$env:USERPROFILE/.ssh/config"
```

Le Bloc-notes propose de créer le fichier : **Oui**. Colle ce contenu :

```
Host vps
    HostName <ip-vps>
    User seb
    IdentityFile ~/.ssh/id_ed25519
```

| Ligne | Rôle |
|---|---|
| `Host vps` | le nom court qu'on tapera après `ssh` |
| `HostName` | la vraie adresse du serveur |
| `User` | l'utilisateur à utiliser sur le serveur |
| `IdentityFile` | la clé privée à présenter |

Enregistre le fichier **sans extension** : le client SSH cherche exactement un fichier nommé `config`.
Dans le Bloc-notes : **Fichier → Enregistrer sous**, **Type : Tous les fichiers (\*.\*)**, nom
**`config`**, dans le dossier `.ssh`. Ferme le Bloc-notes.

Vérifie :

```powershell
Get-ChildItem "$env:USERPROFILE/.ssh"
```

**Résultat attendu** : un fichier `config` (sans `.txt`) à côté de `id_ed25519` et
`id_ed25519.pub`.

**Teste la connexion par clé** :

```powershell
ssh -o PasswordAuthentication=no vps
```

`-o PasswordAuthentication=no` interdit au client de proposer un mot de passe pour cette connexion :
si tu entres, c'est **forcément** la clé qui a fonctionné. C'est une preuve, pas une supposition.

**Résultat attendu** : la passphrase de la clé est demandée, puis l'invite `seb@vps...:~$`.
Le `$` final = utilisateur normal (le `#` était celui de root).

**Teste `sudo`** (sur le VPS, en `seb`) :

```bash
sudo whoami
```

`whoami` affiche l'utilisateur courant ; précédé de `sudo`, la commande s'exécute en root.

**Résultat attendu** : `sudo` demande le mot de passe de `seb`, puis affiche `root`.

## 2.8 Ne taper la passphrase qu'une fois : l'agent SSH (PC, facultatif)

**Objectif** : garder la clé déverrouillée en mémoire pendant la session Windows.

**Pourquoi** : la passphrase protège la clé, mais la retaper à chaque connexion devient vite pénible.
L'agent SSH est un service Windows qui garde la clé déchiffrée **en mémoire** (jamais sur le disque)
et la fournit à `ssh` quand il en a besoin.

```
 ssh vps ──► ssh-agent (clé déverrouillée en mémoire) ──► signature ──► VPS
```

**1. Activer le service** — dans un PowerShell **en administrateur** (touche Windows → `PowerShell`
→ clic droit → *Exécuter en tant qu'administrateur*), car on modifie un service Windows :

```powershell
Set-Service ssh-agent -StartupType Automatic
```

Le service démarrera automatiquement à chaque démarrage de Windows.

```powershell
Start-Service ssh-agent
```

Le démarre tout de suite.

**2. Confier la clé à l'agent** — dans un PowerShell **normal** (ton utilisateur) :

```powershell
ssh-add "$env:USERPROFILE/.ssh/id_ed25519"
```

Tape la passphrase une dernière fois.

**Résultat attendu** : `Identity added: ...`. Désormais `ssh vps` connecte sans rien demander.

> 🎓 Pour les stagiaires : tant que la session Windows est ouverte, quiconque s'assoit devant le PC
> peut se connecter au VPS. Verrouille ton PC (`Windows + L`) dès que tu t'absentes.

## 2.9 Interdire la connexion en root (VPS, en seb)

**Objectif** : refuser toute connexion SSH directe en `root` et limiter les essais par connexion.

**Pourquoi** : maintenant que `seb` se connecte par clé et a `sudo`, plus personne n'a besoin d'entrer
en root par SSH. On retire aux robots leur cible préférée.

### Où mettre la configuration : `sshd_config.d`

Le fichier principal `/etc/ssh/sshd_config` commence par une ligne
`Include /etc/ssh/sshd_config.d/*.conf`. Les fichiers de ce dossier sont donc lus **en premier**,
**par ordre alphabétique**. Et pour le serveur SSH, **la première valeur lue pour une option gagne** :
les suivantes sont ignorées.

```
sshd_config.d/01-hardening.conf   ← lu en 1er : ses valeurs s'appliquent
sshd_config.d/50-cloud-init.conf  ← lu ensuite : ses valeurs pour les mêmes options sont ignorées
sshd_config                       ← lu en dernier
```

On crée donc notre propre fichier avec le préfixe **`01-`** pour qu'il passe avant tous les autres,
y compris ceux qu'a pu déposer l'hébergeur. Avantage supplémentaire : on ne touche pas au fichier
principal, que les mises à jour de Debian peuvent remplacer.

On regarde d'abord ce que contient le dossier :

```bash
ls /etc/ssh/sshd_config.d/
```

Puis on crée notre fichier :

```bash
sudo nano /etc/ssh/sshd_config.d/01-hardening.conf
```

Contenu (pour l'instant, **on garde les mots de passe** : ils serviront à déposer la clé d'un
deuxième PC en 2.10) :

```
PermitRootLogin no
MaxAuthTries 3
```

| Option | Rôle |
|---|---|
| `PermitRootLogin no` | refuse toute connexion SSH en `root`, quelle que soit la méthode |
| `MaxAuthTries 3` | au plus 3 tentatives d'authentification par connexion ; ensuite le serveur coupe. Ralentit les robots et complète fail2ban (2.12) |

Dans `nano` : enregistrer = **`Ctrl+O`** puis **Entrée**, quitter = **`Ctrl+X`**.

**Appliquer** :

```bash
sudo sshd -t && sudo systemctl restart ssh
```

| Élément | Rôle |
|---|---|
| `sshd -t` | *test* : vérifie la syntaxe de toute la configuration sans rien appliquer |
| `&&` | le redémarrage n'a lieu **que si** le test est réussi |
| `systemctl restart ssh` | redémarre le serveur SSH pour charger la nouvelle config. Les sessions déjà ouvertes restent actives |

**Vérifier la configuration effective** :

```bash
sudo sshd -T | grep -Ei "^(permitrootlogin|maxauthtries)"
```

`sshd -T` (majuscule) affiche la configuration **réellement appliquée**, une fois tous les fichiers
fusionnés. `grep -Ei` filtre les lignes voulues (`-E` : expression régulière étendue, `-i` : sans
tenir compte des majuscules).

**Résultat attendu** : `permitrootlogin no` et `maxauthtries 3`.

🔴 **Test dans un nouvel onglet** PowerShell sur le PC, sans fermer les sessions ouvertes :

```powershell
ssh vps
```

**Résultat attendu** : connexion ✅.

```powershell
ssh root@<ip-vps>
```

**Résultat attendu** : refus ❌ (`Permission denied`).

Les deux tests sont bons : la session root de l'étape 2.2 peut maintenant être fermée (`exit`).

## 2.10 Ajouter un deuxième PC (ex. PC boulot)

**Objectif** : autoriser un autre PC à se connecter avec **sa propre** clé.

**Pourquoi maintenant** : tant que les mots de passe sont encore acceptés par le serveur, le
deuxième PC peut déposer sa clé lui-même avec le mot de passe de `seb`. On ne les désactivera
qu'en 2.14, quand tous les PC auront leur clé.

À faire **sur le deuxième PC**, dans **PowerShell** :

1. Vérifier s'il y a déjà une clé :
   ```powershell
   Test-Path "$env:USERPROFILE/.ssh/id_ed25519"
   ```
2. Si `False`, créer la clé (avec un commentaire propre à ce PC) :
   ```powershell
   ssh-keygen -t ed25519 -C "pc-boulot"
   ```
3. Déposer la clé (avec le mot de passe de `seb`). Le dossier `~/.ssh` et ses droits existent déjà
   sur le VPS depuis 2.6 : il suffit d'**ajouter** la clé à la fin du fichier :
   ```powershell
   Get-Content "$env:USERPROFILE/.ssh/id_ed25519.pub" | ssh seb@<ip-vps> "cat >> ~/.ssh/authorized_keys"
   ```
4. Créer le même fichier `config` qu'en **2.7**.
5. Facultatif : l'agent SSH comme en **2.8**.
6. Tester la connexion par clé :
   ```powershell
   ssh -o PasswordAuthentication=no vps
   ```
   **Résultat attendu** : invite `seb@vps...:~$`.

> 💡 Sur un réseau d'entreprise ou de centre de formation, le port 22 sortant peut être filtré.
> Pour vérifier que le réseau laisse passer SSH :
> `Test-NetConnection <ip-vps> -Port 22` → **résultat attendu** : `TcpTestSucceeded : True`.

## 2.11 Pare-feu UFW (VPS)

**Objectif** : n'ouvrir que les ports strictement nécessaires.

**Pourquoi** : tout service qui écoute sur un port ouvert est une porte d'entrée potentielle. On
adopte la politique « tout est fermé, sauf ce qu'on ouvre explicitement ». Seuls trois ports
restent ouverts :

| Port | Usage |
|---|---|
| **22** | SSH (l'administration) |
| **80** | HTTP (Traefik, et la validation des certificats Let's Encrypt) |
| **443** | HTTPS (Traefik, le site lui-même) |

UFW (*Uncomplicated Firewall*) est une interface simple devant le pare-feu du noyau Linux.

```bash
sudo apt install -y ufw
```

```bash
sudo ufw default deny incoming
```

Politique par défaut : **refuser** tout ce qui entre.

```bash
sudo ufw default allow outgoing
```

Autoriser tout ce qui sort (mises à jour, téléchargement d'images Docker…).

```bash
sudo ufw allow OpenSSH
```

Autorise SSH. `OpenSSH` est un profil fourni par le paquet SSH, qui correspond au port `22/tcp`.

```bash
sudo ufw allow 80/tcp
sudo ufw allow 443/tcp
```

Autorise le web.

```bash
sudo ufw enable
```

Active le pare-feu. Il prévient qu'il peut couper les connexions SSH : réponds `y`.

> 💡 À retenir : **l'ordre compte.** On autorise SSH **avant** `ufw enable`. Ainsi, au moment où le
> pare-feu s'active, la règle qui laisse passer ta propre connexion est déjà en place.

```bash
sudo ufw status verbose
```

**Résultat attendu** : `Status: active`, et `22/tcp (OpenSSH)`, `80/tcp`, `443/tcp` en `ALLOW IN`
(plus leurs équivalents `(v6)` pour IPv6).

🔴 Vérifie `ssh vps` dans un nouvel onglet.

> 🎓 Pour les stagiaires : Docker écrit ses propres règles de pare-feu et **contourne UFW** pour les
> ports publiés (`ports:` dans un compose). Un `ports: 5432:5432` serait ouvert sur Internet **même
> si UFW le bloque**. C'est pour ça que, dans notre architecture, **seul Traefik publie des ports**
> (80 et 443) ; l'API et la base ne sont joignables que par le réseau Docker interne.

## 2.12 Fail2ban : bannir les robots (VPS)

**Objectif** : bloquer automatiquement les IP qui accumulent les échecs de connexion.

**Pourquoi** : même avec une clé obligatoire, les robots continuent d'essayer, ce qui remplit les
journaux et consomme des ressources. Fail2ban surveille les journaux de SSH ; quand une IP échoue
trop souvent, il ajoute une règle de pare-feu qui la bloque pour un temps.

```
journal systemd ──► fail2ban compte les échecs par IP
                          │ 5 échecs en 10 min
                          ▼
                    IP bannie 1 h (règle de pare-feu)
```

```bash
sudo apt install -y fail2ban python3-systemd
```

`python3-systemd` permet à fail2ban (écrit en Python) de lire le journal systemd.

```bash
sudo nano /etc/fail2ban/jail.local
```

On écrit nos réglages dans `jail.local` : il complète `jail.conf` (fourni par le paquet) sans le
modifier, donc les mises à jour ne l'écrasent pas.

```ini
[DEFAULT]
bantime  = 1h
findtime = 10m
maxretry = 5
backend  = systemd

[sshd]
enabled = true
```

| Option | Rôle |
|---|---|
| `[DEFAULT]` | réglages communs à toutes les « prisons » (*jails*) |
| `bantime = 1h` | durée du bannissement |
| `findtime = 10m` | fenêtre de temps dans laquelle on compte les échecs |
| `maxretry = 5` | nombre d'échecs tolérés dans cette fenêtre |
| `backend = systemd` | où lire les événements : dans le **journal systemd** |
| `[sshd]` / `enabled = true` | active la surveillance du serveur SSH |

En clair : **5 échecs en 10 minutes → IP bannie pendant 1 heure.**

> 💡 À retenir : Debian 12 journalise via **journald** (le journal de systemd), consulté avec
> `journalctl`, et non plus dans des fichiers texte comme `/var/log/auth.log`. `backend = systemd`
> indique à fail2ban d'aller lire à cet endroit.

```bash
sudo systemctl enable fail2ban
```

Démarrage automatique au boot.

```bash
sudo systemctl restart fail2ban
```

Redémarre le service pour charger `jail.local`.

```bash
sudo fail2ban-client status sshd
```

Affiche l'état de la prison `sshd`.

**Résultat attendu** : les compteurs `Currently failed`, `Total failed`, et la liste `Banned IP list`.

> 📊 Constaté sur notre VPS : **192 tentatives échouées** et une IP déjà bannie quelques minutes
> après la mise en ligne. Excellent exemple à montrer aux stagiaires : un serveur exposé sur Internet
> est attaqué **immédiatement**, par des robots.

Pour retirer une IP de la liste des bannis (par exemple la tienne) :
`sudo fail2ban-client set sshd unbanip <ip>`.

## 2.13 Fuseau horaire et mises à jour automatiques (VPS)

### Fuseau horaire

**Objectif** : afficher l'heure belge dans les journaux, les sauvegardes et les tâches planifiées.

**Pourquoi** : par défaut le VPS est en UTC. Régler le fuseau évite de convertir les heures de tête
quand on lit un journal ou qu'on planifie une sauvegarde.

```bash
sudo timedatectl set-timezone Europe/Brussels
date
```

**Résultat attendu** : `date` affiche l'heure locale avec `CET` (ou `CEST` en été).

### Mises à jour de sécurité automatiques

**Objectif** : installer les correctifs de sécurité de Debian sans intervention.

**Pourquoi** : une faille connue et corrigée reste exploitable tant que la mise à jour n'est pas
installée. `unattended-upgrades` vérifie chaque jour et installe les mises à jour **de sécurité**
automatiquement.

```bash
sudo apt install -y unattended-upgrades
```

```bash
sudo dpkg-reconfigure -plow unattended-upgrades
```

| Élément | Rôle |
|---|---|
| `dpkg-reconfigure` | relance l'assistant de configuration d'un paquet |
| `-plow` | affiche aussi les questions de priorité basse, dont celle qui active les mises à jour automatiques |

Dans l'écran bleu : **Oui**.

**Vérification** :

```bash
cat /etc/apt/apt.conf.d/20auto-upgrades
```

**Résultat attendu** :
- `Update-Package-Lists "1";` → rafraîchir la liste des paquets chaque jour ;
- `Unattended-Upgrade "1";` → installer les mises à jour de sécurité chaque jour.

## 2.14 Interdire complètement les mots de passe (VPS)

**Objectif** : n'accepter **que** les clés SSH.

**Pourquoi** : tant que les mots de passe sont acceptés, un robot peut toujours essayer de deviner
celui de `seb`. Sans mot de passe, la seule façon d'entrer est de posséder une clé privée autorisée :
deviner devient impossible.

⚠️ À faire **quand tous les PC qui doivent se connecter ont déposé leur clé** (2.10).

**Vérifie les clés enregistrées** :

```bash
cat ~/.ssh/authorized_keys
```

**Résultat attendu** : une ligne `ssh-ed25519 ...` par PC, terminée par son commentaire
(`pc-perso`, `pc-boulot`…).

**Modifie le fichier de durcissement** :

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

| Option | Rôle |
|---|---|
| `PermitRootLogin no` | toujours pas de root (2.9) |
| `PasswordAuthentication no` | refuse l'authentification par mot de passe |
| `KbdInteractiveAuthentication no` | refuse aussi la méthode « clavier interactif », une autre façon de demander un mot de passe |
| `PubkeyAuthentication yes` | autorise explicitement les clés |
| `MaxAuthTries 3` | au plus 3 essais par connexion (2.9) |

Comme ce fichier est préfixé `01-`, ces valeurs priment sur celles des autres fichiers de
configuration (voir 2.9).

**Appliquer et vérifier** :

```bash
sudo sshd -t && sudo systemctl restart ssh
sudo sshd -T | grep -Ei "^(permitrootlogin|passwordauthentication|kbdinteractiveauthentication)"
```

**Résultat attendu** : les trois lignes se terminent par `no`.

🔴 Sans fermer la session, sur **chaque PC**, dans PowerShell :

```powershell
ssh vps
```

**Résultat attendu** : connexion ✅.

```powershell
ssh -o PubkeyAuthentication=no seb@<ip-vps>
```

Ce test simule quelqu'un qui n'a **pas** de clé : `-o PubkeyAuthentication=no` empêche le client
d'utiliser la tienne.

**Résultat attendu** : `Permission denied (publickey)` immédiatement, sans même demander de mot de
passe ❌. Le serveur annonce qu'il n'accepte que les clés.

Le mot de passe de `seb` ne sert désormais plus qu'à `sudo`, une fois connecté.

## 2.15 (Optionnel) Swap de 2 Go

**Objectif** : ajouter 2 Go de mémoire de secours sur le disque.

**Pourquoi** : sur un VPS de 4 Go, un pic de mémoire (démarrage de Spring, build…) peut épuiser la
RAM ; le noyau tuerait alors un processus. Le *swap* est un fichier sur le disque où le système
déplace les pages mémoire peu utilisées pour absorber ces pics.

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

| Commande | Rôle |
|---|---|
| `fallocate -l 2G /swapfile` | réserve un fichier de 2 Go |
| `chmod 600 /swapfile` | lisible par root seul (il contiendra des morceaux de mémoire) |
| `mkswap /swapfile` | le formate en zone de swap |
| `swapon /swapfile` | l'active immédiatement |
| `echo '...' \| sudo tee -a /etc/fstab` | l'ajoute à `/etc/fstab` pour qu'il soit réactivé à chaque démarrage (`tee -a` écrit en root, en ajout) |
| `vm.swappiness=10` | n'utiliser le swap qu'en dernier recours (0 à 100 ; défaut 60), car le disque est bien plus lent que la RAM |
| `sysctl --system` | recharge les paramètres du noyau, dont ce nouveau réglage |
| `free -h` | affiche la mémoire (`-h` : unités lisibles) |

**Résultat attendu** : une ligne `Swap:` avec un total de `2,0Gi`.

---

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
