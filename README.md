# Deezer AirPlay

Appli Android (8.0 et plus) qui intègre le lecteur web de Deezer et envoie sa musique en AirPlay vers un ampli (testée pour le Yamaha R-N301).

Android 8 interdit à une appli de capter le son d'une autre appli. Celle-ci intègre donc le lecteur web de Deezer, récupère le son décodé par le navigateur et l'envoie en AirPlay 1 (RAOP : ALAC sur RTP, chiffrement AES si l'ampli le demande).

## Installation

1. Télécharger `app-debug.apk` (onglet **Actions**, dernier build, artefact `deezer-airplay-apk`).
2. `adb install -r app-debug.apk`

## Utilisation

1. Se connecter à Deezer avec **e-mail et mot de passe** (la connexion Google est bloquée par Google dans les applis intégrées).
2. **Choisir l'ampli** : l'appli détecte les récepteurs AirPlay du réseau ; sinon, saisir son adresse IP.
3. **Connecter**, puis lancer un morceau. La ligne d'état indique si la musique part bien vers l'ampli.
4. Le curseur règle le volume AirPlay de l'ampli. Quand l'appli n'est pas connectée, la musique joue sur la tablette.

Il y a environ 2 s de décalage entre une action dans Deezer et le son sur l'ampli : c'est le tampon normal d'AirPlay.

## Diagnostic

`adb logcat -s DeezerAirPlay`

## Code

- `core/` : émetteur AirPlay en Java pur, testé localement (`devtest/`) contre un faux récepteur et le décodeur ALAC d'Apple.
- `assets/hook.js` : capture du son dans la page Deezer (Web Audio).
- Clé AES et sa version chiffrée RSA reprises du projet open source airtunes2.
