package com.csu.pharmacie.entity.cartes;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.UuidGenerator;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * Personne d'un dossier d'enrôlement.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Entity
@Table(name = "cartes_enrolement_personnes", indexes = {
        @Index(name = "idx_cartes_enrp_dossier", columnList = "enrolementId"),
        @Index(name = "idx_cartes_enrp_nin", columnList = "nin"),
        @Index(name = "idx_cartes_enrp_nom", columnList = "nomCle, dateNaissance"),
        @Index(name = "idx_cartes_enrp_prod", columnList = "produite")
})
public class PersonneEnrolee {

    @Id
    @UuidGenerator
    private String id;
    private String enrolementId;
    private String groupeId;
    private String agentId;
    private LocalDate dateEnrolement;
    private int ordre;
    /** ADHERENT ou CHARGE. */
    private String role;
    private String lien;
    private String prenom;
    private String nom;
    private String nomCle;
    private String sexe;
    private LocalDate dateNaissance;
    private String telephone;
    /** NIN (13 chiffres) ou n° d'extrait de naissance. */
    private String nin;
    private String photoId;
    private boolean produite;
    private String carteId;
    private String codeImmatriculation;
    private LocalDateTime dateProduction;
    /** NIN, EXTRAIT ou NOM : règle qui a permis le rapprochement ; MANUEL : décidé par un utilisateur. */
    private String modeRapprochement;
    /** Rapprochement manuel : qui l'a fait et pourquoi (saisie erronée…). */
    private String productionPar;
    @Column(length = 500)
    private String commentaireProduction;
    /** Carte écartée à la main (mauvais rapprochement) : le rapprochement automatique ne la reprend plus. */
    private String carteRefuseeId;
}
