# Suivi de la revue de Spring AI Tool Result Store

## Avant une publication stable

- [ ] Exécuter un parcours avec un modèle distant autorisé et un serveur MCP de test. Utiliser des données synthétiques. Vérifier que le fournisseur accepte les deux schémas, que le modèle retrouve la seconde occurrence par `grep_tool_result` puis `read_tool_result` et que l’action initiale n’est exécutée qu’une fois. Répéter en streaming. Le test automatisé démarre un vrai serveur MCP local et utilise un modèle déterministe.
- [ ] Valider le dimensionnement dans l’environnement cible. Mesurer les latences et le volume stocké sous charge réaliste, en tenant compte du réseau entre l’application et PostgreSQL et du compromis de `STORAGE EXTERNAL` sur les contenus compressibles.

## Points de la revue initiale couverts

- [x] Conserver une action de 150 tokens face à une page de 150 tokens dans un lot de 200 en cas de panne. Vérifier la lecture et la recherche.
- [x] Reprendre les pages après un saut ou une recherche multilingue. Les deux pages suivantes utilisent des lectures bornées. Les offsets des sélections JSON restent séparés.
- [x] [Mesurer la mémoire de JTokkit et l’écart de comptage](docs/token-counting.md). Préserver le comportement des estimateurs personnalisés.
- [x] Vérifier le branchement manuel depuis un autre package et faire échouer explicitement `ToolResultAdvisor.builder()` sans processeur.
- [x] Vérifier l’isolation et la réutilisation autorisée entre requêtes, les attributs des anciens messages et les deux noms réservés.
- [x] Tester le premier nettoyage après initialisation du schéma sur plusieurs démarrages courts.
- [x] Vérifier le [build](README.md#build-and-test) avec PostgreSQL et le succès de GitHub Actions pour le commit de départ `55b6f58`.
