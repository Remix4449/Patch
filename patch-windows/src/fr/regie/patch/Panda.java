package fr.regie.patch;

/**
 * Rien sur Windows : la page d'accueil de Q visualiser a déjà ces boutons, et
 * relayer un ordre depuis le PC le ferait passer pour un ordre donné sur place.
 */
class Panda {
    void demander(String ip, String ordre, String code) { }
    String etat() { return "{}"; }
}
