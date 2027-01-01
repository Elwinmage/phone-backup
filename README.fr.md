# phone-backup

[English](README.md)

Sauvegarde les téléphones Android sur votre propre serveur Linux quand ils rejoignent le Wi-Fi de la maison, avec un historique des sauvegardes précédentes. Pas de cloud, pas de bibliothèque tierce.

- **Application Android** (Android 14+) : photos, vidéos, documents, contacts, SMS, MMS, journal d'appels, agendas, liste des applications et WhatsApp (désactivable).
- **Récepteur** (`server/`, Python 3.11+, bibliothèque standard seule) : un espace par téléphone, des images datées à la façon de [dirvish](https://dirvish.org), lisibles par [ha-host-agent](https://github.com/Elwinmage/ha-host-agent).

## Serveur (Docker)

```bash
cd server
cp .env.example .env        # renseigner DATA_DIR, ADDRESS et HOME_SSID
sudo docker compose up -d --build
```

La même commande sert à mettre à jour. Les téléphones ont besoin du port TCP 8787. Le conteneur ne démarre en root que pour s'attribuer les deux dossiers s'ils sont vides, puis tourne avec `PUID:PGID`.

```bash
alias phone-backup='sudo docker exec -it phone-backup phone-backup'
phone-backup pair "Galaxy Elwin"             # code valable 15 minutes, une seule fois, et QR code
phone-backup pair "Galaxy Elwin" --replace   # téléphone neuf ou réinitialisé, même historique
phone-backup restore "Galaxy Elwin"          # lire ses sauvegardes depuis un autre téléphone
phone-backup list
phone-backup revoke galaxy-elwin             # les sauvegardes sont conservées
```

`DATA_DIR` doit être sur un seul système de fichiers. Laisser `STATE_DIR` tel quel si ha-host-agent surveille ce serveur, et le sauvegarder aussi : il contient le certificat auquel les téléphones font confiance.

### Passer de l'installation sans Docker à Docker

Les téléphones restent associés. Mettre le même `DATA_DIR` dans `.env`, puis :

```bash
sudo systemctl disable --now phone-backup
sudo chown -R 1000:1000 /srv/phone-backup /var/lib/phone-backup   # DATA_DIR, STATE_DIR
sudo rm /usr/local/bin/phone-backup
```

### Sans Docker

`sudo server/packaging/install.sh --data /srv/phone-backup --address 192.168.0.4 --ssid "MON-WIFI"` crée un service systemd, configuré dans `/etc/phone-backup/config.toml`.

## Téléphone (Samsung)

1. Désactiver *Paramètres > Sécurité et confidentialité > Blocage automatique* le temps de l'installation, installer l'APK, puis le réactiver. Tant qu'il est actif, les mises à jour de l'application sont bloquées aussi.
2. Saisir l'adresse et le code, appuyer sur *Associer*, puis autoriser chaque type de données.
3. Si les SMS ou les appels sont refusés (« paramètre restreint ») : paramètres de l'application, menu ⋮, *Autoriser les paramètres restreints*.
4. Autoriser la sauvegarde en arrière-plan et désactiver la suspension des applis inutilisées : sinon, Android retire les autorisations au bout de quelques mois sans ouvrir l'application. Puis appuyer sur *Sauvegarder maintenant*. Ce premier passage n'a pas de limite de durée ; il lui faut le Wi-Fi et il reprend où il s'est arrêté.

Ensuite, une sauvegarde démarre quand le téléphone rejoint le Wi-Fi (au plus une par heure), avec une tentative toutes les 3 heures. Le nom du Wi-Fi n'est utilisé que si la position est autorisée « Toujours », comme Android l'exige. Dans tous les cas, le certificat du serveur est vérifié avant tout envoi.

## Surveillance

[ha-host-agent](https://github.com/Elwinmage/ha-host-agent) trouve seul les téléphones si son agent tourne sur ce serveur : dernière sauvegarde, fichiers restant à envoyer, alerte après 3 jours (avertissement) et 7 jours (critique) sans sauvegarde complète, ou quand un type de données n'est plus reçu.

## Ce qui est conservé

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

- Les photos, vidéos et médias WhatsApp supprimés du téléphone restent dans chaque nouvelle image. Si une photo est remplacée, l'ancienne reste à côté sous le nom `nom~hash.jpg`.
- Le reste suit l'historique : les 10 dernières images, une par jour sur 30 jours, une par mois sur 12 mois.
- Un fichier inchangé d'une image à l'autre ne prend sa place qu'une fois (liens physiques). **Ne jamais modifier un fichier dans une image : il changerait dans toutes. En faire une copie.** C'est un historique, pas une deuxième copie : sauvegarder `data_dir` sur un autre disque.

## Restaurer sur un autre téléphone

Sur le serveur, avec le nom ou l'identifiant de l'ancien téléphone (voir `phone-backup list`) :

```bash
phone-backup restore "Galaxy Elwin"
```

Ce code donne au nouveau téléphone un accès **en lecture seule** pendant 7 jours : le serveur refuse toute requête qui écrit, et aucune image n'expire pendant ce temps. Ne pas utiliser `pair` avant la fin.

1. Connecter les comptes Google et Samsung, et installer WhatsApp **sans l'ouvrir**.
2. Installer l'APK, saisir le code, choisir l'image et les données, appuyer sur *Restaurer*. La restauration reprend après une interruption et peut être relancée sans créer de doublons.
3. Android ne laisse écrire les messages qu'à l'application SMS par défaut : accepter, puis remettre l'application habituelle quand c'est demandé. Les photos et le reste ne sont copiés qu'après, car Android peut tuer l'application à ce moment-là. Les SMS reçus entre-temps sont conservés, un MMS peut être perdu.
4. Appuyer sur *Importer les contacts* s'ils ne sont pas revenus avec le compte, et réinstaller les applications depuis la liste.
5. Ouvrir WhatsApp avec le même numéro et accepter la sauvegarde locale. Si elle était chiffrée de bout en bout, son mot de passe ou sa clé est indispensable.
6. Appuyer sur *Terminer*, puis lancer `phone-backup pair "Galaxy Elwin" --replace` pour sauvegarder le nouveau téléphone avec le même historique.

Rien n'est écrasé sur le téléphone : une photo qui porte le nom d'une autre est écrite à côté. Les agendas restaurés sont des agendas locaux à part. Pour récupérer des fichiers sans téléphone, les **copier** depuis `tree/` (en root).

## Limites

- Les données privées et les réglages des autres applications ne sont pas accessibles sans root.
- Les discussions RCS ne sont sauvegardées que si l'application de messagerie les place dans la base SMS/MMS d'Android.
- Les sauvegardes WhatsApp sont chiffrées : garder la clé ou le mot de passe WhatsApp ailleurs.
- Les fichiers sont chiffrés pendant le transfert, mais stockés en clair sur le serveur, lisibles par root et par le service.

## Compiler

GitHub Actions fabrique un APK de test à chaque push. Pour des versions qui se mettent à jour entre elles, créer une clé une fois pour toutes avec `scripts/make-keystore.sh`, enregistrer les deux secrets indiqués, puis lancer le workflow *Release*.
