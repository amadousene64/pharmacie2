import { useQuery } from '@tanstack/react-query';
import { CheckCircle2, Undo2 } from 'lucide-react';
import { useState } from 'react';
import { api } from '../lib/api';
import { date, TYPES_ENROLEMENT } from '../lib/format';
import { useProfil } from '../lib/session';
import type { Carte, DossierEnrolement, PersonneEnrolee } from '../lib/types';
import { EtatCarte } from './cartes';
import { Bouton, Encart, Fenetre, Pastille, Photo, Saisie, Tableau, Telephone, useAction, Vide } from './ui';

export function EtatEnrolement({ d }: { d: DossierEnrolement }) {
  const { nbProduites: n, nbPersonnes: t } = d.enrolement;
  return <Pastille ton={n === t ? 'vert' : n ? 'bleu' : 'orange'}>{n === t ? (t > 1 ? 'Toutes produites' : 'Produite') : n ? `${n} sur ${t} produites` : 'À produire'}</Pastille>;
}

export function TableauEnrolements({ dossiers, avecAgent, actions }: { dossiers: DossierEnrolement[]; avecAgent?: boolean; actions?: (d: DossierEnrolement) => React.ReactNode }) {
  const [ouvertId, setOuvertId] = useState<string>();
  // toujours la version à jour du dossier (après un rapprochement manuel, la liste est relue)
  const ouvert = dossiers.find((d) => d.enrolement.id === ouvertId);
  const { est } = useProfil();
  const corriger = est('ADMIN', 'CARTES_DISTRIBUTION');
  const [aProduire, setAProduire] = useState<PersonneEnrolee>();
  const [aRemettre, setARemettre] = useState<PersonneEnrolee>();
  return (
    <>
      <Tableau lignes={dossiers} cle={(d) => d.enrolement.id} onLigne={(d) => setOuvertId(d.enrolement.id)} vide="Aucun enrôlement sur cette période." colonnes={[
        { titre: 'Adhérent', principale: true, cellule: (d) => <span>{d.enrolement.adherentNom}<small>{d.enrolement.numero}</small></span> },
        { titre: 'Date', cellule: (d) => date(d.enrolement.dateEnrolement) },
        { titre: 'Type', cellule: (d) => <span>{TYPES_ENROLEMENT[d.enrolement.type]}{d.enrolement.lieu && <small>{d.enrolement.lieu}</small>}</span> },
        ...(avecAgent ? [{ titre: 'Agent', cellule: (d: DossierEnrolement) => d.enrolement.agentNom }] : []),
        { titre: 'Personnes', cellule: (d) => d.enrolement.nbPersonnes },
        { titre: 'Cartes', cellule: (d) => <EtatEnrolement d={d} /> },
        ...(actions ? [{ titre: '', cellule: (d: DossierEnrolement) => <span className="actions" onClick={(e) => e.stopPropagation()}>{actions(d)}</span> }] : []),
      ]} />
      {ouvert && (
        <Fenetre large titre={`Enrôlement ${ouvert.enrolement.numero}`} onFermer={() => setOuvertId(undefined)}>
          <p>{TYPES_ENROLEMENT[ouvert.enrolement.type]} du {date(ouvert.enrolement.dateEnrolement)}, par {ouvert.enrolement.agentNom}{ouvert.enrolement.lieu && ` – ${ouvert.enrolement.lieu}`}
            {ouvert.enrolement.type === 'RAJOUT' && ` – adhérent ${ouvert.enrolement.adherentNom} (${ouvert.enrolement.adherentCode ?? 'sans code'})`}</p>
          {ouvert.personnes.map((p) => (
            <div className="personne fiche" key={p.id} style={{ display: 'flex' }}>
              <Photo id={p.photoId} nom={`${p.prenom} ${p.nom}`} taille="grande" />
              <div className="pile">
                <div><b>{p.prenom} {p.nom}</b> <Pastille ton="bleu">{p.role === 'ADHERENT' ? 'Adhérent' : p.lien}</Pastille> <Pastille ton={p.produite ? 'vert' : 'orange'}>{p.produite ? `Produite – ${p.codeImmatriculation}` : 'À produire'}</Pastille></div>
                <p className="discret">{p.sexe === 'F' ? 'Née' : 'Né'} le {date(p.dateNaissance)}{p.nin && ` · pièce ${p.nin}`}{p.telephone && <> · <Telephone numero={p.telephone} /></>}</p>
                {(p.modeRapprochement || p.productionPar) && <p className="discret">{libelleRapprochement(p)}</p>}
                {corriger && (
                  <div className="actions">
                    {p.produite
                      ? <Bouton variante="lien" icone={<Undo2 size={15} />} onClick={() => setARemettre(p)}>Remettre « à produire »</Bouton>
                      : <Bouton icone={<CheckCircle2 size={16} />} onClick={() => setAProduire(p)}>Marquer produite</Bouton>}
                  </div>
                )}
              </div>
            </div>
          ))}
          <div><h3>Reçu de paiement</h3><Photo id={ouvert.enrolement.recuId} nom="Reçu" taille="grande" /></div>
        </Fenetre>
      )}
      {aProduire && <FenetreProduction p={aProduire} onFermer={() => setAProduire(undefined)} />}
      {aRemettre && <FenetreRemiseAProduire p={aRemettre} onFermer={() => setARemettre(undefined)} />}
    </>
  );
}

function libelleRapprochement(p: PersonneEnrolee) {
  const mode = { NIN: 'Rapprochée automatiquement (NIN)', EXTRAIT: "Rapprochée automatiquement (n° d'extrait)", NOM: 'Rapprochée automatiquement (nom et date de naissance)', MANUEL: 'Marquée produite à la main' }[p.modeRapprochement ?? ''];
  if (!p.productionPar) return mode;
  return `${mode ?? 'Remise « à produire »'} par ${p.productionPar}${p.commentaireProduction ? ` : ${p.commentaireProduction}` : ''}`;
}

interface Proposition { carte: Carte; dejaRelieeA: string | null }

/**
 * Rapprochement manuel : la saisie de l'enrôlement contenait une erreur (nom, date, NIN) et le rapprochement
 * automatique n'a pas reconnu la carte. On choisit la carte parmi les plus proches, ou, si elle n'est pas
 * dans la base, on marque la personne produite avec un motif.
 */
function FenetreProduction({ p, onFermer }: { p: PersonneEnrolee; onFermer: () => void }) {
  const nom = `${p.prenom} ${p.nom}`;
  const propositions = useQuery({ queryKey: ['propositions', p.id], queryFn: () => api.lire<Proposition[]>(`/enrolements/personnes/${p.id}/propositions`) });
  const [choisie, setChoisie] = useState<Carte>();
  const [sansCarte, setSansCarte] = useState(false);
  const [code, setCode] = useState('');
  const [motif, setMotif] = useState('');
  const marquer = useAction(
    () => api.poster(`/enrolements/personnes/${p.id}/production`, { carteId: choisie?.id ?? null, codeImmatriculation: sansCarte ? code : null, commentaire: motif }),
    () => { onFermer(); return `${nom} est marqué(e) produit(e).`; },
  );
  const pret = choisie ? true : sansCarte && motif.trim().length >= 5;
  return (
    <Fenetre large titre={`Marquer produite : ${nom}`} onFermer={onFermer} pied={
      <>
        <Bouton onClick={onFermer}>Annuler</Bouton>
        <Bouton variante="plein" icone={<CheckCircle2 size={17} />} disabled={!pret} enCours={marquer.isPending} onClick={() => marquer.mutate(undefined)}>Marquer produite</Bouton>
      </>
    }>
      <p className="discret">Enrôlé(e) : <b>{nom}</b>, {p.sexe === 'F' ? 'née' : 'né'} le {date(p.dateNaissance)}{p.nin && `, pièce ${p.nin}`}.
        Cartes proches (même NIN, même nom, ou même date de naissance avec un nom voisin) :</p>
      {propositions.isLoading ? <p className="discret">Recherche…</p> : !propositions.data?.length ? <Vide>Aucune carte proche trouvée.</Vide> : (
        <div className="propositions" role="radiogroup" aria-label="Carte produite">
          {propositions.data.map(({ carte: c, dejaRelieeA }) => (
            <label key={c.id} className={`proposition${choisie?.id === c.id ? ' choisie' : ''}${dejaRelieeA ? ' deja-reliee' : ''}`}>
              <input type="radio" name="carte" disabled={!!dejaRelieeA} checked={choisie?.id === c.id} onChange={() => { setChoisie(c); setSansCarte(false); }} />
              <span>
                <b>{c.nomComplet}</b> – {c.codeImmatriculation ?? c.numeroCarte}
                <small>{[c.sexe, c.dateNaissance && `né(e) le ${date(c.dateNaissance)}`, c.commune].filter(Boolean).join(' · ')}</small>
                {dejaRelieeA && <small className="rouge">Déjà reliée à {dejaRelieeA}</small>}
              </span>
              <EtatCarte carte={c} />
            </label>
          ))}
        </div>
      )}
      <label className="case">
        <input type="checkbox" checked={sansCarte} onChange={(e) => { setSansCarte(e.target.checked); if (e.target.checked) setChoisie(undefined); }} />
        La carte n'est pas dans la liste (pas encore importée, ou informations trop différentes)
      </label>
      {sansCarte && <Saisie libelle="Code d'immatriculation (si connu)" majuscules valeur={code} onValeur={setCode} />}
      <label className="champ">
        <span>Motif{sansCarte ? ' (obligatoire)' : ' (facultatif)'}</span>
        <textarea rows={2} maxLength={480} value={motif} onChange={(e) => setMotif(e.target.value)} placeholder="Ex. : prénom mal saisi à l'enrôlement (MOUHAMED au lieu de MAMADOU)." />
      </label>
    </Fenetre>
  );
}

/** Retour à « à produire » : mauvais rapprochement (homonyme…) ou erreur ; la carte écartée n'est plus reprise automatiquement. */
function FenetreRemiseAProduire({ p, onFermer }: { p: PersonneEnrolee; onFermer: () => void }) {
  const nom = `${p.prenom} ${p.nom}`;
  const [motif, setMotif] = useState('');
  const remettre = useAction(() => api.supprimer(`/enrolements/personnes/${p.id}/production?motif=${encodeURIComponent(motif)}`),
    () => { onFermer(); return `${nom} est de nouveau « à produire ».`; });
  return (
    <Fenetre titre={`Remettre « à produire » : ${nom}`} onFermer={onFermer} pied={
      <>
        <Bouton onClick={onFermer}>Annuler</Bouton>
        <Bouton variante="plein" icone={<Undo2 size={17} />} disabled={motif.trim().length < 5} enCours={remettre.isPending} onClick={() => remettre.mutate(undefined)}>Remettre à produire</Bouton>
      </>
    }>
      <p>{nom} est actuellement relié(e) à la carte <b>{p.codeImmatriculation ?? '—'}</b>.</p>
      {p.modeRapprochement && p.modeRapprochement !== 'MANUEL' && (
        <Encart>Rapprochement automatique : cette carte ne lui sera plus proposée automatiquement.</Encart>
      )}
      <label className="champ">
        <span>Motif (obligatoire)</span>
        <textarea rows={2} maxLength={480} value={motif} onChange={(e) => setMotif(e.target.value)} placeholder="Ex. : rapprochée par erreur avec un homonyme (date de naissance différente)." />
      </label>
    </Fenetre>
  );
}
