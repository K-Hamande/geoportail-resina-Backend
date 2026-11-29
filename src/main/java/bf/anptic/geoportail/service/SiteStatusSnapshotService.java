package bf.anptic.geoportail.service;

import bf.anptic.geoportail.model.Equipment;
import bf.anptic.geoportail.model.Site;
import bf.anptic.geoportail.model.enums.NodeStatus;
import bf.anptic.geoportail.model.enums.SiteGravite;
import bf.anptic.geoportail.repository.EquipmentRepository;
import bf.anptic.geoportail.repository.SiteRepository;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;

// Calcule le statut (ANPTIC + LAN) de TOUS les sites actifs EN UNE SEULE
// PASSE (4 requetes SQL au total, quel que soit le nombre de sites),
// plutot que d'appeler AnpticStatusService/LanStatusService site par site
// (qui, eux, sont optimises pour l'affichage d'UN site, pas pour un
// calcul en masse - les appeler en boucle sur 1600+ sites provoquerait
// des milliers de requetes sequentielles, beaucoup trop lent).
//
// Reutilise par MapService (carte) et IncidentService (alertes).
@Service
public class SiteStatusSnapshotService {

    // Pour chaque site, on prend l'equipement "Routeur" (liaison WAN),
    // ou a defaut le premier equipement du site (meme regle que
    // AnpticStatusService, mais ici calculee pour TOUS les sites d'un
    // coup grace a DISTINCT ON).
    // traffic_entrant/traffic_sortant : necessaires pour appliquer la
    // regle "trafic reel" (voir buildSnapshot) - sinon identique a avant.
    private static final String SELECT_ANPTIC_BULK = """
            SELECT DISTINCT ON (ge.siteadmin_id)
                   ge.siteadmin_id, ge.status, ge.technologie, n.down_since,
                   ge.traffic_entrant, ge.traffic_sortant
            FROM public.geo_equipement ge
            JOIN public.nodes n ON n.id = ge.object_id
            ORDER BY ge.siteadmin_id,
                     CASE WHEN ge.type ILIKE '%rout%' THEN 0 ELSE 1 END,
                     ge.object_id
            """;

    // down_since (jointure sur nodes, meme principe que pour l'ANPTIC) :
    // sert a determiner depuis quand le LAN d'un site est reellement en
    // panne (rapport de test, anomalie A08 - avant ce correctif, une
    // alerte LAN affichait toujours "a l'instant", recalculee a chaque
    // rafraichissement, jamais la vraie date de debut de panne). LEFT
    // JOIN (pas INNER) : un equipement present dans object_properties
    // mais sans ligne nodes correspondante doit rester compte dans les
    // totaux/pannes du site, simplement sans down_since disponible.
    private static final String SELECT_STATUTS_EQUIPEMENTS = """
            SELECT op.object_id, op.status, n.down_since
            FROM public.object_properties op
            LEFT JOIN public.nodes n ON n.id = op.object_id
            WHERE op.object_id IN (:ids)
            """;

    private final SiteRepository siteRepository;
    private final EquipmentRepository equipmentRepository;
    private final JdbcTemplate netxmsJdbcTemplate;
    private final NamedParameterJdbcTemplate netxmsNamedJdbcTemplate;

    public SiteStatusSnapshotService(SiteRepository siteRepository,
                                      EquipmentRepository equipmentRepository,
                                      @Qualifier("netxmsJdbcTemplate") JdbcTemplate netxmsJdbcTemplate,
                                      @Qualifier("netxmsNamedJdbcTemplate") NamedParameterJdbcTemplate netxmsNamedJdbcTemplate) {
        this.siteRepository = siteRepository;
        this.equipmentRepository = equipmentRepository;
        this.netxmsJdbcTemplate = netxmsJdbcTemplate;
        this.netxmsNamedJdbcTemplate = netxmsNamedJdbcTemplate;
    }

    public List<SiteStatusSnapshot> computeAll() {
        List<Site> sites = siteRepository.findByActifTrue();

        // 1) Statut ANPTIC (WAN) de tous les sites, en une requete.
        Map<Integer, AnpticRow> anpticBySiteAdminId = new HashMap<>();
        netxmsJdbcTemplate.query(SELECT_ANPTIC_BULK, rs -> {
            int siteAdminId = rs.getInt("siteadmin_id");
            anpticBySiteAdminId.put(siteAdminId, new AnpticRow(
                    (Integer) rs.getObject("status"),
                    rs.getString("technologie"),
                    rs.getLong("down_since"),
                    rs.getString("traffic_entrant"),
                    rs.getString("traffic_sortant")
            ));
        });

        // 2) Equipements LAN declares localement, regroupes par site.
        Map<String, List<Equipment>> equipmentsBySiteId = new HashMap<>();
        for (Equipment eq : equipmentRepository.findAll()) {
            if (eq.getSite() == null) continue;
            equipmentsBySiteId.computeIfAbsent(eq.getSite().getSiteId(), k -> new ArrayList<>()).add(eq);
        }

        // 3) Statut REEL de tous ces equipements, en une requete groupee.
        List<Integer> tousLesObjectIds = equipmentsBySiteId.values().stream()
                .flatMap(List::stream)
                .map(Equipment::getNetxmsObjectId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();

        Map<Integer, EquipementStatutRow> statutParObjectId = new HashMap<>();
        if (!tousLesObjectIds.isEmpty()) {
            netxmsNamedJdbcTemplate.query(SELECT_STATUTS_EQUIPEMENTS,
                    new MapSqlParameterSource("ids", tousLesObjectIds), rs -> {
                        statutParObjectId.put(rs.getInt("object_id"), new EquipementStatutRow(
                                (Integer) rs.getObject("status"), rs.getLong("down_since")));
                    });
        }

        // 4) Assemblage final, site par site, uniquement en memoire (plus
        // aucun acces base ici).
        List<SiteStatusSnapshot> snapshots = new ArrayList<>();
        for (Site site : sites) {
            snapshots.add(buildSnapshot(site, anpticBySiteAdminId, equipmentsBySiteId, statutParObjectId));
        }
        return snapshots;
    }

    private SiteStatusSnapshot buildSnapshot(Site site,
                                              Map<Integer, AnpticRow> anpticBySiteAdminId,
                                              Map<String, List<Equipment>> equipmentsBySiteId,
                                              Map<Integer, EquipementStatutRow> statutParObjectId) {
        NodeStatus anpticStatus = NodeStatus.UNKNOWN;
        String technologie = null;
        Instant indisponibleDepuis = null;
        // Amendement "Tableau de bord et gestion des sites" : classement
        // du site en 5 niveaux mutuellement exclusifs (Critique/Majeur/
        // Moyen/Normal/Inconnu), a partir du PIRE code NetXMS brut parmi
        // le routeur WAN et tous les equipements LAN du site - voir
        // SiteGravite.combiner/finaliser pour le detail du mapping.
        // graviteAnptic/graviteLan sont les MEMES niveaux mais calcules
        // separement pour chaque sous-systeme (pas combines) - utilises
        // par IncidentService pour trier les alertes decideur par
        // criticite (Critique/Majeur/Moyen) plutot que par le seul statut
        // agrege OK/WARN/KO.
        SiteGravite graviteSite = null;
        Integer codeAnptic = null;

        if (site.getNetxmsNodeId() != null) {
            AnpticRow row = anpticBySiteAdminId.get(site.getNetxmsNodeId());
            if (row != null) {
                technologie = row.technologie();

                // BUG CORRIGE (rapport de test, anomalie A03) : "Mon site"
                // (AnpticStatusService) traite un equipement comme
                // disponible des qu'un trafic reel est mesure, MEME SI le
                // statut NetXMS brut n'est pas Normal (beaucoup
                // d'equipements n'ont pas de supervision active bien
                // configuree - regle produit deja validee). Jusqu'ici
                // cette regle n'etait appliquee QUE sur cette page : un
                // meme site pouvait donc s'afficher "Actif" sur Mon site
                // et "Indisponible" sur Alertes/Carte/tableau de bord
                // (qui passent tous par ce service-ci, SANS cette regle).
                // Appliquee ici aussi pour que TOUT le reseau soit
                // coherent avec "Mon site", plutot que l'inverse.
                Double debitSortant = AnpticStatusService.parseNombre(row.trafficSortant());
                Double debitEntrant = AnpticStatusService.parseNombre(row.trafficEntrant());
                boolean trafficReel = (debitSortant != null && debitSortant > 0)
                        || (debitEntrant != null && debitEntrant > 0);

                anpticStatus = trafficReel ? NodeStatus.OK : NodeStatus.fromNetXmsSeverityCode(row.status());
                if (anpticStatus != NodeStatus.OK && row.downSince() != 0) {
                    indisponibleDepuis = Instant.ofEpochSecond(row.downSince());
                }
                // Gravite fine (Critique/Majeur/Moyen) basee sur le MEME
                // statut effectif (apres regle trafic), pas le code brut
                // seul - sinon anpticStatus=OK mais graviteAnptic=CRITIQUE
                // recreerait une incoherence equivalente ailleurs (tri des
                // alertes, categories du tableau de bord).
                codeAnptic = trafficReel ? 0 : row.status();
                graviteSite = SiteGravite.combiner(graviteSite, codeAnptic);
            }
        }
        SiteGravite graviteAnptic = SiteGravite.depuisUnCode(codeAnptic);

        List<Equipment> equipements = equipmentsBySiteId.getOrDefault(site.getSiteId(), List.of());
        int total = equipements.size();
        int actifs = 0;
        SiteGravite graviteLan = null;
        // Rapport de test, anomalie A08 : date de debut de panne LAN la
        // plus ancienne parmi les equipements actuellement en panne du
        // site - remplace l'ancien "Instant.now()" fixe (recalcule a
        // chaque rafraichissement, donc toujours "a l'instant").
        Instant lanIndisponibleDepuis = null;
        for (Equipment eq : equipements) {
            EquipementStatutRow ligne = statutParObjectId.get(eq.getNetxmsObjectId());
            Integer rawStatus = ligne != null ? ligne.status() : null;
            if (NodeStatus.fromNetXmsSeverityCode(rawStatus) == NodeStatus.OK) {
                actifs++;
            } else if (ligne != null && ligne.downSince() != 0) {
                Instant depuis = Instant.ofEpochSecond(ligne.downSince());
                if (lanIndisponibleDepuis == null || depuis.isBefore(lanIndisponibleDepuis)) {
                    lanIndisponibleDepuis = depuis;
                }
            }
            graviteSite = SiteGravite.combiner(graviteSite, rawStatus);
            graviteLan = SiteGravite.combiner(graviteLan, rawStatus);
        }
        int pannes = total - actifs;
        NodeStatus lanStatus = total == 0 ? NodeStatus.OK
                : pannes == 0 ? NodeStatus.OK
                : pannes >= total ? NodeStatus.KO
                : NodeStatus.WARN;

        return new SiteStatusSnapshot(site, anpticStatus, technologie, indisponibleDepuis, lanStatus, pannes, total,
                SiteGravite.finaliser(graviteSite), graviteAnptic, SiteGravite.finaliser(graviteLan),
                lanIndisponibleDepuis);
    }

    private record AnpticRow(Integer status, String technologie, long downSince,
                              String trafficEntrant, String trafficSortant) {}

    private record EquipementStatutRow(Integer status, long downSince) {}
}