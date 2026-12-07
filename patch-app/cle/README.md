# La clé de signature

L'APK est signé par une clé fixe : Android refuse d'installer une mise à jour
signée par une autre clé que la version déjà en place. Sans clé fixe, deux APK
de suite ne s'enchaîneraient jamais.

Cette clé **n'est plus dans le dépôt** (il est public : n'importe qui aurait pu
signer un faux APK accepté comme mise à jour). Elle vit dans les secrets du dépôt
(`Settings → Secrets and variables → Actions`) :

- `PATCH_KEYSTORE_BASE64` : le fichier `.jks` encodé en base 64
- `PATCH_KEYSTORE_PASSWORD` : son mot de passe (le même pour la clé)
- alias attendu : `patch`

Le travail `apk` de `.github/workflows/apk.yml` réécrit le fichier au début de la
construction et s'arrête avec un message clair si les secrets manquent.

## Créer la clé (une fois)

```
keytool -genkeypair -v -storetype PKCS12 -keystore patch.jks -alias patch \
  -keyalg RSA -keysize 4096 -validity 11000 -dname "CN=Patch"
base64 -w0 patch.jks   # à coller dans PATCH_KEYSTORE_BASE64
```

Garde `patch.jks` et son mot de passe en lieu sûr hors du dépôt : les perdre
oblige à désinstaller l'application pour installer la suivante.

Changer de clé oblige à désinstaller l'application une fois avant de réinstaller
(le patch et la feuille de gradateurs sont effacés : les exporter avant).
