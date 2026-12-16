# Étape 3 — Installer Docker

**Objectif** : Docker Engine + plugin Compose depuis le **dépôt officiel Docker**
(pas le paquet `docker.io` de Debian, souvent en retard).

Toutes les commandes se lancent sur le VPS, connecté avec `ssh vps` (utilisateur `seb`, noté `<admin>` ci-dessous).

## 3.1 Ajouter le dépôt Docker

```bash
sudo install -m 0755 -d /etc/apt/keyrings
sudo curl -fsSL https://download.docker.com/linux/debian/gpg -o /etc/apt/keyrings/docker.asc
sudo chmod a+r /etc/apt/keyrings/docker.asc

echo "deb [arch=$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/docker.asc] https://download.docker.com/linux/debian $(. /etc/os-release && echo "$VERSION_CODENAME") stable" \
  | sudo tee /etc/apt/sources.list.d/docker.list > /dev/null

sudo apt update
```

> `$VERSION_CODENAME` vaut `bookworm` sur Debian 12 et `trixie` sur Debian 13 : la commande s’adapte toute seule. En cas de doute, la procédure de référence est
> sur https://docs.docker.com/engine/install/debian/

## 3.2 Installer

```bash
sudo apt install -y docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin
```

| Paquet | Rôle |
|---|---|
| `docker-ce` | Le moteur Docker (fait tourner les conteneurs) |
| `docker-ce-cli` | La commande `docker` |
| `containerd.io` | Le composant bas niveau qui exécute les conteneurs |
| `docker-buildx-plugin` | La construction d'images (`docker build`) |
| `docker-compose-plugin` | La commande `docker compose` |

Vérifier :

```bash
sudo systemctl status docker --no-pager
sudo docker version --format '{{.Server.Version}}'
docker compose version
```

Attendu : `active (running)`. Sur notre VPS : Docker **29.10.2**, Compose **v5.8.1**.

> Les lignes `Deleting nftables ... error` au démarrage sont de niveau `info` : Docker tente de
> supprimer des règles qui n'existent pas encore. Sans conséquence.

> ℹ️ Une ligne `zzz-lxc-service.conf` dans le statut indique que le VPS est un **conteneur LXC**
> (cas du VPS LWS). Docker y fonctionne, mais il faut le vérifier (tests 3.4 et 3.6).
> En LXC, un fichier de swap (étape 2.15) n'est généralement **pas** possible.

> ⚠️ Docker **29+** exige une version récente de Traefik : utiliser **Traefik ≥ v3.6.1** (étape 4).

## 3.3 Utiliser Docker sans sudo

```bash
sudo usermod -aG docker <admin>
exit
```

Reconnecte-toi (`ssh vps`) pour que le groupe soit pris en compte, puis :

```bash
groups
```

`docker` doit apparaître dans la liste.

> ⚠️ Être dans le groupe `docker` équivaut à être **root** sur la machine (on peut monter `/` dans un
> conteneur). Ne mets dans ce groupe que des comptes de confiance : toi et `deploy`.

## 3.4 Premiers tests

Un conteneur démarre (sans `sudo`) :

```bash
docker run --rm hello-world
```

Attendu : `Hello from Docker!`.

Un conteneur a accès à Internet (important en LXC) :

```bash
docker run --rm alpine wget -qO- https://example.com | head -5
```

Attendu : du HTML (`<!doctype html>...`).

## 3.5 Limiter la taille des logs

Par défaut, les logs des conteneurs grossissent sans limite et peuvent **remplir le disque**.
On limite chaque conteneur à 3 fichiers de 10 Mo.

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

```bash
sudo systemctl restart docker
docker info --format '{{.LoggingDriver}}'
```

Attendu : `local`.

> Si Docker ne redémarre pas : faute dans le JSON. L'erreur s'affiche avec
> `sudo journalctl -u docker -n 20 --no-pager`.

## 3.6 Un conteneur est-il joignable depuis Internet ?

Test indispensable avant Traefik (surtout en LXC, où l'hébergeur pourrait bloquer) :

```bash
docker run -d --name test-web -p 80:80 nginx:alpine
docker ps
```

`docker ps` doit montrer `0.0.0.0:80->80/tcp`. Sur le PC, ouvrir `http://<ip-vps>` dans le navigateur :
la page **« Welcome to nginx! »** doit s'afficher.

Nettoyage (le port 80 est réservé à Traefik) :

```bash
docker rm -f test-web
docker image prune -a -f
```

## 3.7 Préparer les dossiers

```bash
sudo mkdir -p /opt/infra /opt/apps
sudo chown <admin>:<admin> /opt/infra
ls -l /opt
```

`/opt/infra` appartient à `<admin>`. `/opt/apps` sera confié à l'utilisateur `deploy` à l'[étape 6](06-github-actions.md).
Le dossier `/opt/containerd` est interne à Docker : ne pas y toucher.

## ✅ Checklist

- [ ] `docker` = `active (running)`
- [ ] `docker run --rm hello-world` fonctionne sans `sudo`
- [ ] Les conteneurs ont accès à Internet
- [ ] Rotation des logs configurée (`local`)
- [ ] « Welcome to nginx! » visible depuis le navigateur du PC, puis conteneur de test supprimé
- [ ] `/opt/infra` et `/opt/apps` créés
