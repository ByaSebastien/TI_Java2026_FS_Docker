# Étape 3 — Installer Docker

**Objectif** : installer Docker Engine et le plugin Compose depuis le **dépôt officiel Docker**, les
tester, puis préparer les dossiers qui accueilleront l'infra et les applis.

**Pourquoi** : tout ce qui tournera sur le VPS (Traefik, Portainer, le front, l'API, PostgreSQL) sera
un **conteneur**. Docker est donc le socle de tout le reste.

On installe depuis le dépôt officiel de Docker plutôt que le paquet `docker.io` de Debian : ce dernier
suit le rythme de Debian et est souvent plusieurs versions en retard. Le dépôt officiel fournit la
version actuelle du moteur et de Compose, celle que décrit la documentation Docker.

Toutes les commandes de ce guide se lancent **connecté au VPS** (`ssh vps`), avec ton utilisateur
personnel (`seb`, noté `<admin>` ci-dessous).

## 3.1 Ajouter le dépôt Docker

**Objectif** : apprendre à `apt` où trouver les paquets Docker, et comment vérifier qu'ils viennent
bien de Docker.

**Pourquoi** : `apt` refuse d'installer un paquet dont il ne peut pas vérifier la signature. On lui
fournit donc la **clé publique GPG** de Docker, puis on déclare le dépôt en précisant que ses paquets
doivent être signés par cette clé, et par aucune autre.

```bash
sudo install -m 0755 -d /etc/apt/keyrings
sudo curl -fsSL https://download.docker.com/linux/debian/gpg -o /etc/apt/keyrings/docker.asc
sudo chmod a+r /etc/apt/keyrings/docker.asc

echo "deb [arch=$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/docker.asc] https://download.docker.com/linux/debian $(. /etc/os-release && echo "$VERSION_CODENAME") stable" \
  | sudo tee /etc/apt/sources.list.d/docker.list > /dev/null

sudo apt update
```

| Élément | Rôle |
|---|---|
| `install -m 0755 -d /etc/apt/keyrings` | Crée le dossier des clés de dépôts avec les bons droits (lisible par tous, modifiable par root) |
| `curl -fsSL … -o …/docker.asc` | Télécharge la clé publique de Docker. `-f` échoue proprement en cas d'erreur HTTP, `-s` silencieux, `-S` affiche quand même les erreurs, `-L` suit les redirections |
| `chmod a+r` | Rend la clé lisible par tous, pour que `apt` puisse la lire |
| `deb [...] https://download.docker.com/linux/debian … stable` | La ligne de dépôt : type `deb` (paquets binaires), URL, version de Debian, canal `stable` |
| `arch=$(dpkg --print-architecture)` | Limite le dépôt à l'architecture du VPS (`amd64` en général) |
| `signed-by=/etc/apt/keyrings/docker.asc` | N'accepte que les paquets signés par **cette** clé |
| `$(. /etc/os-release && echo "$VERSION_CODENAME")` | Insère le nom de code de la version de Debian |
| `sudo tee /etc/apt/sources.list.d/docker.list > /dev/null` | Écrit la ligne dans un fichier appartenant à root (`tee` est lancé avec `sudo`, pas `echo`) sans l'afficher à l'écran |
| `apt update` | Recharge la liste des paquets disponibles, dépôt Docker compris |

> 💡 `$VERSION_CODENAME` vaut `bookworm` sur Debian 12 et `trixie` sur Debian 13 : la commande
> s'adapte toute seule. La procédure de référence est sur https://docs.docker.com/engine/install/debian/

**Résultat attendu** : `apt update` liste une ligne `download.docker.com` parmi les dépôts lus.

## 3.2 Installer

**Objectif** : installer le moteur, la commande `docker` et les plugins.

```bash
sudo apt install -y docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin
```

| Paquet | Rôle |
|---|---|
| `docker-ce` | Le moteur Docker (le démon `dockerd`, qui gère images, conteneurs, réseaux et volumes) |
| `docker-ce-cli` | La commande `docker`, qui envoie tes ordres au moteur |
| `containerd.io` | Le composant bas niveau qui exécute réellement les conteneurs |
| `docker-buildx-plugin` | La construction d'images (`docker build`) |
| `docker-compose-plugin` | La commande `docker compose`, pour décrire plusieurs conteneurs dans un fichier YAML |

`-y` répond « oui » d'avance à la confirmation d'installation.

Vérifie l'installation :

```bash
sudo systemctl status docker --no-pager
sudo docker version --format '{{.Server.Version}}'
docker compose version
```

| Commande | Ce qu'elle montre |
|---|---|
| `systemctl status docker --no-pager` | L'état du service Docker, affiché directement sans pagination |
| `docker version --format '{{.Server.Version}}'` | La version du moteur uniquement (`--format` extrait un champ précis) |
| `docker compose version` | La version de Compose |

**Résultat attendu** : `active (running)`. Sur notre VPS : Docker **29.10.2**, Compose **v5.8.1**.
Le service est aussi activé au démarrage : Docker se relance tout seul après un redémarrage du VPS.

> ℹ️ **Compatibilité** : Docker 29 nécessite **Traefik ≥ v3.6.1**, d'où la version utilisée à
> l'[étape 4](04-infra-traefik-portainer.md).

> ℹ️ **VPS en conteneur LXC** : si le statut mentionne un fichier `zzz-lxc-service.conf`, le VPS est
> lui-même un conteneur **LXC** (c'est le cas chez LWS). Docker tourne alors à l'intérieur d'un
> conteneur, ce qui fonctionne très bien. Les tests des sections 3.4 et 3.6 confirment justement que
> les conteneurs accèdent à Internet et sont joignables de l'extérieur. Dans ce type de VPS, la mémoire
> est gérée par l'hôte : le swap optionnel de l'[étape 2](02-securiser-vps.md) (2.15) ne s'y applique
> généralement pas.

## 3.3 Utiliser Docker sans sudo

**Objectif** : pouvoir taper `docker …` sans `sudo`.

**Pourquoi** : la commande `docker` parle au moteur via un fichier spécial, le socket
`/var/run/docker.sock`, accessible à root et au groupe `docker`. En t'ajoutant à ce groupe, tu peux
piloter Docker directement. C'est aussi ce qui permettra à l'utilisateur `deploy` de lancer
`docker compose` lors des déploiements automatiques ([étape 6](06-github-actions.md)).

```bash
sudo usermod -aG docker <admin>
exit
```

| Élément | Rôle |
|---|---|
| `usermod -aG docker <admin>` | Ajoute (`-a`, *append*) l'utilisateur au groupe (`-G`) `docker`, sans le retirer de ses autres groupes |
| `exit` | Ferme la session : les groupes ne sont lus qu'à la connexion |

Reconnecte-toi (`ssh vps`) pour que le groupe soit pris en compte, puis :

```bash
groups
```

**Résultat attendu** : `docker` apparaît dans la liste.

> 💡 **À retenir** : être dans le groupe `docker` équivaut à être **root** sur la machine. Un membre
> du groupe peut lancer un conteneur qui monte `/` (tout le disque du VPS) et y modifier n'importe quel
> fichier. On n'y met donc que des comptes de confiance : toi et `deploy`.

## 3.4 Premiers tests

**Objectif** : vérifier qu'un conteneur démarre, puis qu'il a accès à Internet.

**Pourquoi** : ces deux tests valident les fondations dont dépendront les étapes suivantes. Tous les
services tourneront en conteneurs, et Traefik devra joindre Let's Encrypt depuis le sien pour obtenir
les certificats.

Un conteneur démarre (sans `sudo`) :

```bash
docker run --rm hello-world
```

| Élément | Rôle |
|---|---|
| `docker run` | Télécharge l'image si nécessaire, crée un conteneur et le lance |
| `--rm` | Supprime le conteneur dès qu'il se termine : pas de reste après le test |
| `hello-world` | Image officielle minuscule qui affiche un message puis s'arrête |

**Résultat attendu** : `Hello from Docker!`. Le moteur fonctionne, et ton utilisateur a bien les droits.

Un conteneur a accès à Internet :

```bash
docker run --rm alpine wget -qO- https://example.com | head -5
```

| Élément | Rôle |
|---|---|
| `alpine` | Image Linux très légère (quelques Mo) |
| `wget -qO- https://example.com` | Exécuté **dans** le conteneur : télécharge la page en silence (`-q`) et l'écrit sur la sortie standard (`-O-`) |
| `\| head -5` | Exécuté sur le VPS : n'affiche que les 5 premières lignes |

**Résultat attendu** : du HTML (`<!doctype html>...`). Le réseau des conteneurs, la résolution DNS et
la sortie vers Internet fonctionnent.

## 3.5 Limiter la taille des logs

**Objectif** : que les logs des conteneurs ne puissent jamais remplir le disque.

**Pourquoi** : Docker conserve tout ce qu'un conteneur écrit sur sa sortie standard. Par défaut, ces
logs grossissent sans limite. Une API un peu bavarde qui tourne des mois finit par occuper des Go, et
un disque plein bloque la base de données et Docker lui-même. On règle donc une **rotation** : chaque
conteneur garde au maximum 3 fichiers de 10 Mo, soit 30 Mo, et les plus anciens sont effacés
automatiquement.

```bash
sudo nano /etc/docker/daemon.json
```

```json
{
  "log-driver": "local",
  "log-opts": {
    "max-size": "10m",
    "max-file": "3"
  }
}
```

| Clé | Rôle |
|---|---|
| `log-driver: local` | Format de stockage des logs optimisé et compressé, conçu pour la rotation (le pilote par défaut, `json-file`, prend plus de place) |
| `max-size: 10m` | Taille maximale d'un fichier de log avant de passer au suivant |
| `max-file: 3` | Nombre de fichiers conservés par conteneur |

`/etc/docker/daemon.json` est le fichier de configuration du moteur. Il est lu au démarrage de Docker,
d'où le redémarrage :

```bash
sudo systemctl restart docker
docker info --format '{{.LoggingDriver}}'
```

**Résultat attendu** : `local`.

> 🎓 **Pour les stagiaires** : ce réglage s'applique aux conteneurs **créés après** la modification.
> C'est pour cela qu'on le fait maintenant, avant d'installer Traefik et les applis. `docker logs` et
> les logs affichés dans Portainer continuent de fonctionner normalement.

## 3.6 Vérifier qu'un conteneur est joignable depuis Internet

**Objectif** : valider la chaîne complète **navigateur → Internet → VPS → conteneur**.

**Pourquoi** : c'est exactement le chemin que suivront les visiteurs une fois Traefik installé. En le
testant maintenant avec un simple serveur web, on sait que l'infrastructure réseau est prête, et
l'étape 4 peut se concentrer uniquement sur Traefik.

```bash
docker run -d --name test-web -p 80:80 nginx:alpine
docker ps
```

| Élément | Rôle |
|---|---|
| `-d` | *Detached* : le conteneur tourne en arrière-plan et te rend la main |
| `--name test-web` | Donne un nom fixe au conteneur, pratique pour le supprimer ensuite |
| `-p 80:80` | Publie le port 80 du VPS vers le port 80 du conteneur (`port_hôte:port_conteneur`) |
| `nginx:alpine` | Serveur web Nginx, en version légère |
| `docker ps` | Liste les conteneurs en cours d'exécution |

**Résultat attendu** : `docker ps` montre `0.0.0.0:80->80/tcp`. Sur ton PC, ouvre `http://<ip-vps>`
dans le navigateur (avec `http://`, puisqu'il n'y a pas encore de HTTPS) : la page
**« Welcome to nginx! »** s'affiche.

Une fois le test validé, on nettoie : le port 80 est réservé à Traefik, qui sera le seul point
d'entrée du serveur.

```bash
docker rm -f test-web
docker image prune -a -f
```

| Élément | Rôle |
|---|---|
| `docker rm -f test-web` | Arrête et supprime le conteneur de test en une seule commande (`-f`, *force*) |
| `docker image prune -a -f` | Supprime toutes les images non utilisées par un conteneur (`-a`), sans demander de confirmation (`-f`) : ici `hello-world`, `alpine` et `nginx` |

## 3.7 Préparer les dossiers

**Objectif** : créer les deux emplacements décrits dans le [README](README.md) : `/opt/infra` pour
Traefik et Portainer, `/opt/apps` pour les applis.

**Pourquoi** : `/opt` est l'emplacement prévu sous Linux pour les logiciels « ajoutés » qui ne
viennent pas des paquets du système. Séparer l'infra et les applis permet de donner à chacun son
propriétaire : toi pour l'infra, l'utilisateur `deploy` pour les applis.

```bash
sudo mkdir -p /opt/infra /opt/apps
sudo chown <admin>:<admin> /opt/infra
ls -l /opt
```

| Élément | Rôle |
|---|---|
| `mkdir -p` | Crée les dossiers (et leurs parents si besoin), sans erreur s'ils existent déjà |
| `chown <admin>:<admin> /opt/infra` | Te donne la propriété de `/opt/infra` (utilisateur:groupe) : tu pourras y éditer les fichiers sans `sudo` |
| `ls -l /opt` | Affiche le contenu de `/opt` avec propriétaires et droits |

**Résultat attendu** : `/opt/infra` appartient à `<admin>`. `/opt/apps` reste à root pour l'instant :
il sera confié à l'utilisateur `deploy` à l'[étape 6](06-github-actions.md).

Tu verras aussi un dossier `/opt/containerd` : il est créé et géré par Docker pour son
fonctionnement interne, on n'y touche pas.

## ✅ Checklist

- [ ] `docker` = `active (running)`
- [ ] `docker run --rm hello-world` fonctionne sans `sudo`
- [ ] Les conteneurs ont accès à Internet
- [ ] Rotation des logs configurée (`local`)
- [ ] « Welcome to nginx! » visible depuis le navigateur du PC, puis conteneur de test supprimé
- [ ] `/opt/infra` et `/opt/apps` créés
