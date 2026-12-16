# Suivi de la revue de Spring AI Tool Result Store

## Avant une publication stable

- [ ] Valider le dimensionnement dans l’environnement cible. Mesurer les latences et le volume stocké sous charge réaliste, en tenant compte du réseau entre l’application et PostgreSQL et du compromis de `STORAGE EXTERNAL` sur les contenus compressibles.

## Points de la revue initiale couverts

- [x] [Valider les deux outils avec Gemma sur AI Horde et un serveur MCP local](README.md#remote-model-and-mcp). Sur des données synthétiques, le modèle a retrouvé le reçu de la seconde occurrence et appelé le serveur une seule fois en mode classique et en streaming.
- [x] [Comparer les performances sur fichiers et PostgreSQL](README.md#concurrent-replay) à 1, 8 et 24 clients, puis isoler les effets du pool, des écritures et de la compression.
- [x] Conserver une action de 150 tokens face à une page de 150 tokens dans un lot de 200 en cas de panne. Vérifier la lecture et la recherche.
- [x] Reprendre les pages après un saut ou une recherche multilingue. Les deux pages suivantes utilisent des lectures bornées. Les offsets des sélections JSON restent séparés.
- [x] [Mesurer la mémoire de JTokkit et l’écart de comptage](docs/token-counting.md). Préserver le comportement des estimateurs personnalisés.
- [x] Vérifier le branchement manuel depuis un autre package et faire échouer explicitement `ToolResultAdvisor.builder()` sans processeur.
- [x] Vérifier l’isolation et la réutilisation autorisée entre requêtes, les attributs des anciens messages et les deux noms réservés.
- [x] Tester le premier nettoyage après initialisation du schéma sur plusieurs démarrages courts.
- [x] Vérifier le [build](README.md#build-and-test) avec PostgreSQL et le succès de GitHub Actions pour le commit de départ `55b6f58`.
