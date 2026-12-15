# Suite de la revue de Spring AI Tool Result Store

Le commit `a4c6faf` a passé 47 tests sous Java 21, dont les tests H2 et PostgreSQL. Le modèle est déterministe et le client MCP simulé. La vérification sur Linux se suit dans [GitHub Actions](https://github.com/MattSerra06/spring-ai-tool-output-offload/actions).

## À traiter en priorité

- [ ] **Préserver les résultats d’actions en cas de panne.** Dans `ToolResultProcessor`, réduire les pages relisibles avant de sacrifier un résultat qui respecte son plafond individuel. Tester un lot limité à 200 tokens, une action à 150, une lecture à 150 et un stockage en panne. L’action doit rester intacte et la lecture doit pouvoir être redemandée.
- [ ] **Reprendre la pagination après une recherche ou un saut.** Dans `ReadToolResultCallback`, mémoriser aussi la position UTF-8 après une lecture brute par `find`. Vérifier sur du texte multilingue qu’une recherche suivie de deux `nextOffset` sans filtre ne provoque qu’un chargement complet. Garder la sélection JSON séparée du curseur brut.
- [ ] **Mesurer la mémoire du comptage.** Profiler JTokkit sur une chaîne de plusieurs millions de lettres sans espace. Si le pic est excessif, tester le comptage par fenêtres Unicode, mesurer l’écart en tokens et préserver le comportement des estimateurs personnalisés.

## Couverture et API

- [ ] Tester le guide de branchement manuel depuis un autre package. Éviter que `ToolResultAdvisor.builder()` crée silencieusement l’advisor parent. Le point d’entrée actuel est `ToolResultAdvisor.builder(processor)`.
- [ ] Tester la relecture d’une référence dans une seconde requête `ChatClient` avec la portée par défaut, puis une portée autorisée stable. Vérifier également les attributs des anciens messages structurés et le conflit de nom avec `read_tool_result`.
- [ ] Vérifier le nettoyage après plusieurs démarrages plus courts que `cleanup-interval`. Évaluer un premier passage au démarrage une fois le schéma disponible.
- [ ] Faire un essai de bout en bout avec un serveur MCP réel et un modèle distant avant publication d’une version stable.

## Vérification

Suivre le [guide de test](README.md#build-and-test) avec une base PostgreSQL isolée, puis exécuter `./mvnw -B -ntp spring-javaformat:validate clean verify`. Vérifier que les deux tests PostgreSQL ont bien tourné. Contrôler le dernier commit de `main` dans GitHub Actions.
