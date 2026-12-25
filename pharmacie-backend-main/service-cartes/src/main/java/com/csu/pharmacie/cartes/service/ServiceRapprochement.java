package com.csu.pharmacie.cartes.service;

import com.csu.pharmacie.cartes.config.Session;
import com.csu.pharmacie.cartes.depot.DepotCarte;
import com.csu.pharmacie.cartes.depot.DepotEnrolement;
import com.csu.pharmacie.cartes.depot.DepotLigneReclamation;
import com.csu.pharmacie.cartes.depot.DepotPersonne;
import com.csu.pharmacie.cartes.depot.DepotReclamation;
import com.csu.pharmacie.cartes.regles.Normalisation;
import com.csu.pharmacie.entity.cartes.CarteBeneficiaire;
import com.csu.pharmacie.entity.cartes.LigneReclamation;
import com.csu.pharmacie.entity.cartes.PersonneEnrolee;
import com.csu.pharmacie.entity.cartes.ReclamationCarte;
import com.csu.pharmacie.entity.cartes.StatutCarte;
import com.csu.pharmacie.entity.cartes.StatutLigneReclamation;
import com.csu.pharmacie.commun.web.ExceptionMetier;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Relie les cartes produites aux enrôlements saisis et aux réclamations en attente. */
@Service
@RequiredArgsConstructor
public class ServiceRapprochement {

    private final DepotCarte cartes;
    private final DepotPersonne personnes;
    private final DepotEnrolement enrolements;
    private final DepotLigneReclamation lignes;
    private final DepotReclamation reclamations;
    private final ServiceNotifications notifications;
    private final ServiceJournal journal;

    public record Bilan(int enrolements, int reclamations) {
    }

    /** À chaque import : seules les cartes nouvelles sont examinées. */
    @Transactional
    public Bilan apresImport(List<CarteBeneficiaire> nouvelles) {
        return new Bilan(rapprocherEnrolements(nouvelles, personnes.findByProduiteFalse()), rapprocherReclamations(nouvelles));
    }

    /** Relance complète, à la demande de l'administrateur. */
    @Transactional
    public Bilan toutRapprocher() {
        List<PersonneEnrolee> attente = personnes.findByProduiteFalse();
        Map<String, CarteBeneficiaire> candidates = new LinkedHashMap<>();
        parPaquets(attente.stream().map(PersonneEnrolee::getNin).toList(), cartes::findByNinIn)
                .forEach(c -> candidates.put(c.getId(), c));
        parPaquets(attente.stream().map(PersonneEnrolee::getNomCle).toList(), cartes::findByNomCleIn)
                .forEach(c -> candidates.put(c.getId(), c));
        List<LigneReclamation> signalees = lignes.enAttenteDeCarte();
        List<CarteBeneficiaire> signalables = new ArrayList<>(
                parPaquets(signalees.stream().map(l -> Normalisation.code(l.getNumeroCarte())).toList(), cartes::findByNumeroNormaliseIn));
        signalables.addAll(parPaquets(signalees.stream().map(l -> Normalisation.code(l.getCodeProduit())).toList(), cartes::findByCodeNormaliseIn));
        Bilan bilan = new Bilan(rapprocherEnrolements(candidates.values(), attente), rapprocherReclamations(signalables));
        journal.tracer("Rapprochement relancé", "Enrôlements", bilan.enrolements() + " personne(s), " + bilan.reclamations() + " réclamation(s)");
        return bilan;
    }

    // ────────────────────────────── enrôlements ──────────────────────────────

    /**
     * Trois règles, de la plus sûre à la moins sûre : même NIN ; même n° d'extrait et même date
     * de naissance ; même nom et même date de naissance si la correspondance est unique. Chaque
     * règle parcourt toutes les cartes avant la suivante : un nom ne prend jamais la place d'un NIN.
     */
    private int rapprocherEnrolements(Collection<CarteBeneficiaire> nouvelles, List<PersonneEnrolee> attente) {
        if (attente.isEmpty() || nouvelles.isEmpty()) {
            return 0;
        }
        Set<String> prises = new HashSet<>();
        Set<String> dossiers = new HashSet<>();
        List<PersonneEnrolee> trouvees = new ArrayList<>();

        Map<String, List<CarteBeneficiaire>> parNin = indexer(nouvelles, CarteBeneficiaire::getNin);
        for (String mode : List.of("NIN", "EXTRAIT")) {
            for (PersonneEnrolee p : attente) {
                boolean nin = Normalisation.ninValide(p.getNin());
                if (p.isProduite() || p.getNin() == null || nin != mode.equals("NIN")) {
                    continue;
                }
                parNin.getOrDefault(p.getNin(), List.of()).stream()
                        .filter(c -> !prises.contains(c.getId()) && !c.getId().equals(p.getCarteRefuseeId()))
                        .filter(c -> nin || p.getDateNaissance() != null && p.getDateNaissance().equals(c.getDateNaissance()))
                        .findFirst().ifPresent(c -> lier(p, c, mode, prises, trouvees, dossiers));
            }
        }

        Map<String, List<PersonneEnrolee>> parNom = attente.stream()
                .filter(p -> !p.isProduite() && p.getDateNaissance() != null && p.getNomCle() != null)
                .collect(Collectors.groupingBy(p -> p.getNomCle() + "|" + p.getDateNaissance()));
        indexer(nouvelles, c -> c.getNomCle() == null || c.getDateNaissance() == null ? null : c.getNomCle() + "|" + c.getDateNaissance())
                .forEach((cle, homonymes) -> {
                    List<PersonneEnrolee> candidats = parNom.getOrDefault(cle, List.of());
                    List<CarteBeneficiaire> libres = homonymes.stream().filter(c -> !prises.contains(c.getId())).toList();
                    if (candidats.size() == 1 && libres.size() == 1) {
                        // Deux NIN valides et différents : ce sont deux personnes, malgré le même nom.
                        if (!ninsContraires(candidats.get(0), libres.get(0)) && !libres.get(0).getId().equals(candidats.get(0).getCarteRefuseeId())) {
                            lier(candidats.get(0), libres.get(0), "NOM", prises, trouvees, dossiers);
                        }
                        return;
                    }
                    for (CarteBeneficiaire carte : libres) {
                        List<PersonneEnrolee> memeAgent = candidats.stream()
                                .filter(p -> !p.isProduite() && agentsDe(carte).contains(p.getAgentId()) && !ninsContraires(p, carte)
                                        && !carte.getId().equals(p.getCarteRefuseeId())).toList();
                        if (memeAgent.size() == 1) {
                            lier(memeAgent.get(0), carte, "NOM", prises, trouvees, dossiers);
                        }
                    }
                });

        personnes.saveAllAndFlush(trouvees);
        dossiers.forEach(this::recompter);
        return trouvees.size();
    }

    private void lier(PersonneEnrolee p, CarteBeneficiaire c, String mode, Set<String> prises,
                      List<PersonneEnrolee> trouvees, Set<String> dossiers) {
        p.setProduite(true);
        p.setCarteId(c.getId());
        p.setCodeImmatriculation(c.getCodeImmatriculation());
        p.setDateProduction(c.getDateProduction());
        p.setModeRapprochement(mode);
        if (c.getPhotoId() == null && p.getPhotoId() != null) {
            c.setPhotoId(p.getPhotoId());
            cartes.save(c);
        }
        prises.add(c.getId());
        trouvees.add(p);
        dossiers.add(p.getEnrolementId());
    }

    // ────────────────────────────── rapprochement manuel ──────────────────────────────

    /**
     * Une saisie erronée (nom, date, NIN) peut empêcher le rapprochement automatique : un utilisateur
     * marque alors la personne « produite », en désignant la carte si elle est dans la base, sinon avec
     * un motif (et le code d'immatriculation s'il le connaît).
     */
    @Transactional
    public PersonneEnrolee marquerProduite(String personneId, String carteId, String code, String commentaire) {
        PersonneEnrolee p = personnes.findById(personneId).orElseThrow(() -> ExceptionMetier.introuvable("Personne enrôlée introuvable."));
        if (p.isProduite()) {
            throw ExceptionMetier.conflit(p.getPrenom() + " " + p.getNom() + " est déjà marqué(e) produit(e).");
        }
        String motif = commentaire == null ? null : commentaire.trim();
        if (motif != null && motif.isEmpty()) {
            motif = null;
        }
        CarteBeneficiaire c = null;
        if (carteId != null && !carteId.isBlank()) {
            c = cartes.findById(carteId).orElseThrow(() -> ExceptionMetier.introuvable("Carte introuvable."));
            List<PersonneEnrolee> deja = personnes.findByCarteIdIn(List.of(carteId));
            if (!deja.isEmpty()) {
                PersonneEnrolee autre = deja.get(0);
                throw ExceptionMetier.conflit("Cette carte est déjà reliée à " + autre.getPrenom() + " " + autre.getNom()
                        + " : remettez d'abord cette personne « à produire ».");
            }
        } else if (motif == null || motif.length() < 5) {
            throw ExceptionMetier.invalide("Sans carte choisie, indiquez le motif (ex. : nom mal saisi à l'enrôlement, carte vérifiée).");
        }
        Session s = Session.courante();
        p.setProduite(true);
        p.setModeRapprochement("MANUEL");
        p.setProductionPar(s.nom());
        p.setCommentaireProduction(motif);
        if (c != null) {
            p.setCarteId(c.getId());
            p.setCodeImmatriculation(c.getCodeImmatriculation());
            p.setDateProduction(c.getDateProduction() != null ? c.getDateProduction() : LocalDateTime.now());
            if (c.getPhotoId() == null && p.getPhotoId() != null) {
                c.setPhotoId(p.getPhotoId());
                cartes.save(c);
            }
        } else {
            p.setCarteId(null);
            p.setCodeImmatriculation(code == null || code.isBlank() ? null : Normalisation.code(code));
            p.setDateProduction(LocalDateTime.now());
        }
        personnes.save(p);
        recompter(p.getEnrolementId());
        journal.tracer("Enrôlé marqué produit (manuel)", p.getPrenom() + " " + p.getNom(),
                (c != null ? "carte " + (c.getCodeImmatriculation() != null ? c.getCodeImmatriculation() : c.getNumeroCarte()) : "sans carte")
                        + (motif == null ? "" : " – " + motif));
        return p;
    }

    /**
     * Retour à « à produire » : erreur de saisie corrigée, ou mauvais rapprochement automatique. La carte
     * écartée n'est plus proposée par le rapprochement automatique pour cette personne.
     */
    @Transactional
    public PersonneEnrolee remettreAProduire(String personneId, String commentaire) {
        PersonneEnrolee p = personnes.findById(personneId).orElseThrow(() -> ExceptionMetier.introuvable("Personne enrôlée introuvable."));
        if (!p.isProduite()) {
            throw ExceptionMetier.conflit(p.getPrenom() + " " + p.getNom() + " est déjà « à produire ».");
        }
        String motif = commentaire == null ? "" : commentaire.trim();
        if (motif.length() < 5) {
            throw ExceptionMetier.invalide("Indiquez pourquoi cette personne n'est pas produite (ex. : rapprochée par erreur avec un homonyme).");
        }
        String ancienne = p.getCodeImmatriculation();
        if (p.getCarteId() != null && !"MANUEL".equals(p.getModeRapprochement())) {
            p.setCarteRefuseeId(p.getCarteId());
        }
        p.setProduite(false);
        p.setCarteId(null);
        p.setCodeImmatriculation(null);
        p.setDateProduction(null);
        p.setModeRapprochement(null);
        p.setProductionPar(Session.courante().nom());
        p.setCommentaireProduction(motif);
        personnes.save(p);
        recompter(p.getEnrolementId());
        journal.tracer("Enrôlé remis à produire (manuel)", p.getPrenom() + " " + p.getNom(),
                (ancienne == null ? "" : "carte " + ancienne + " écartée – ") + motif);
        return p;
    }

    /**
     * Cartes qui pourraient être celle de la personne malgré une erreur de saisie : même NIN, même nom,
     * ou même date de naissance avec un prénom ou un nom proche. Les cartes déjà reliées à un enrôlé sont
     * signalées.
     */
    @Transactional(readOnly = true)
    public List<Proposition> propositions(String personneId) {
        PersonneEnrolee p = personnes.findById(personneId).orElseThrow(() -> ExceptionMetier.introuvable("Personne enrôlée introuvable."));
        Map<String, CarteBeneficiaire> trouvees = new LinkedHashMap<>();
        if (p.getNin() != null) cartes.findByNinIn(List.of(p.getNin())).forEach(c -> trouvees.put(c.getId(), c));
        if (p.getNomCle() != null) cartes.findByNomCleIn(List.of(p.getNomCle())).forEach(c -> trouvees.put(c.getId(), c));
        if (p.getDateNaissance() != null) {
            String pr = Normalisation.texte(p.getPrenom()), no = Normalisation.texte(p.getNom());
            cartes.findTop300ByDateNaissance(p.getDateNaissance()).stream()
                    .filter(c -> proche(pr, Normalisation.texte(c.getPrenom())) || proche(no, Normalisation.texte(c.getNom())))
                    .forEach(c -> trouvees.put(c.getId(), c));
        }
        trouvees.remove(p.getCarteRefuseeId());
        Map<String, PersonneEnrolee> reliees = personnes.findByCarteIdIn(trouvees.keySet()).stream()
                .collect(Collectors.toMap(PersonneEnrolee::getCarteId, x -> x, (a, b) -> a));
        return trouvees.values().stream().limit(15).map(c -> {
            PersonneEnrolee r = reliees.get(c.getId());
            return new Proposition(com.csu.pharmacie.cartes.dto.CarteResume.de(c),
                    r == null ? null : r.getPrenom() + " " + r.getNom());
        }).toList();
    }

    /** Carte proposée ; {@code dejaRelieeA} : enrôlé auquel elle est déjà reliée, le cas échéant. */
    public record Proposition(com.csu.pharmacie.cartes.dto.CarteResume carte, String dejaRelieeA) {
    }

    /** Même mot, ou une à deux lettres d'écart (faute de frappe). */
    private static boolean proche(String a, String b) {
        if (a == null || b == null || a.isEmpty() || b.isEmpty()) return false;
        if (a.equals(b)) return true;
        int max = Math.max(a.length(), b.length()) >= 6 ? 2 : 1;
        if (Math.abs(a.length() - b.length()) > max) return false;
        int[] prec = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) prec[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            int[] cour = new int[b.length() + 1];
            cour[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                cour[j] = Math.min(Math.min(cour[j - 1] + 1, prec[j] + 1), prec[j - 1] + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1));
            }
            prec = cour;
        }
        return prec[b.length()] <= max;
    }

    private static boolean ninsContraires(PersonneEnrolee p, CarteBeneficiaire c) {
        return Normalisation.ninValide(p.getNin()) && Normalisation.ninValide(c.getNin()) && !p.getNin().equals(c.getNin());
    }

    private static Set<String> agentsDe(CarteBeneficiaire c) {
        Set<String> agents = new HashSet<>();
        agents.add(c.getAgentId());
        agents.add(c.getEnroleParId());
        agents.remove(null);
        return agents;
    }

    private void recompter(String enrolementId) {
        enrolements.findById(enrolementId).ifPresent(e -> {
            List<PersonneEnrolee> membres = personnes.findByEnrolementIdOrderByOrdre(enrolementId);
            e.setNbPersonnes(membres.size());
            e.setNbProduites((int) membres.stream().filter(PersonneEnrolee::isProduite).count());
            enrolements.save(e);
        });
    }

    // ────────────────────────────── réclamations ──────────────────────────────

    private int rapprocherReclamations(Collection<CarteBeneficiaire> nouvelles) {
        Map<String, List<CarteBeneficiaire>> parNumero = indexer(nouvelles, CarteBeneficiaire::getNumeroNormalise);
        Map<String, List<CarteBeneficiaire>> parCode = indexer(nouvelles, CarteBeneficiaire::getCodeNormalise);
        int liees = 0;
        for (LigneReclamation ligne : lignes.enAttenteDeCarte()) {
            CarteBeneficiaire carte = premiere(parNumero, Normalisation.code(ligne.getNumeroCarte()));
            carte = carte != null ? carte : premiere(parCode, Normalisation.code(ligne.getCodeProduit()));
            if (carte != null && lierReclamation(ligne, carte)) {
                liees++;
            }
        }
        return liees;
    }

    /**
     * Lie une carte à la personne réclamée. Une carte qui n'avait pas d'agent revient à celui
     * qui a réclamé. Faux si la carte est déjà liée à une autre réclamation.
     */
    @Transactional
    public boolean lierReclamation(LigneReclamation ligne, CarteBeneficiaire carte) {
        if (carte.getReclamationLigneId() != null && !carte.getReclamationLigneId().equals(ligne.getId())) {
            return false;
        }
        ligne.setCarteId(carte.getId());
        ligne.setStatut(StatutLigneReclamation.CARTE_RECUE);
        lignes.save(ligne);
        carte.setReclamationLigneId(ligne.getId());
        ReclamationCarte dossier = reclamations.findById(ligne.getReclamationId()).orElseThrow();
        if (carte.getAgentId() == null && carte.getStatut() == StatutCarte.PRODUITE) {
            carte.setAgentId(dossier.getAgentId());
            carte.setAgentNom(dossier.getAgentNom());
            carte.setAttribuePar("Réclamation " + dossier.getNumero());
            carte.setDateAttribution(LocalDateTime.now());
        }
        cartes.save(carte);
        notifications.envoyer(dossier.getAgentId(), "La carte de " + carte.getNomComplet() + " (réclamation " + dossier.getNumero()
                + ") est produite.", "/reclamations/" + dossier.getId());
        return true;
    }

    // ────────────────────────────── outils ──────────────────────────────

    private static <T> T premiere(Map<String, List<T>> index, String cle) {
        List<T> trouvees = cle == null ? List.of() : index.getOrDefault(cle, List.of());
        return trouvees.isEmpty() ? null : trouvees.get(0);
    }

    private static Map<String, List<CarteBeneficiaire>> indexer(Collection<CarteBeneficiaire> cartes,
                                                                Function<CarteBeneficiaire, String> cle) {
        Map<String, List<CarteBeneficiaire>> index = new HashMap<>();
        for (CarteBeneficiaire carte : cartes) {
            String valeur = cle.apply(carte);
            if (valeur != null) {
                index.computeIfAbsent(valeur, k -> new ArrayList<>()).add(carte);
            }
        }
        return index;
    }

    /** Une clause IN par paquet de 1 000 : PostgreSQL limite le nombre de paramètres d'une requête. */
    static <T> List<T> parPaquets(Collection<String> cles, Function<Collection<String>, List<T>> requete) {
        List<String> distinctes = cles.stream().filter(Objects::nonNull).distinct().toList();
        List<T> resultat = new ArrayList<>();
        for (int i = 0; i < distinctes.size(); i += 1000) {
            resultat.addAll(requete.apply(distinctes.subList(i, Math.min(distinctes.size(), i + 1000))));
        }
        return resultat;
    }
}
