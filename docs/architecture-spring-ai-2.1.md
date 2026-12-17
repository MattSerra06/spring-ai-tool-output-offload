# Spring AI Tool Result Store — intégration avec Spring AI 2.1

Le [guide de démarrage](../README.md) décrit les deux starters. Ce document détaille le comportement vérifié avec Spring AI 2.1.0, Spring Boot 4.2.0 et Java 21.

## Parcours d’une requête

```text
ChatClient.Builder configuré par Spring Boot
  └─ ToolResultAdvisor (spécialisation de ToolCallingAdvisor)
      └─ ajoute read_tool_result et grep_tool_result puis pilote la boucle du modèle
          └─ ToolResultStoringManager
              ├─ 1. ToolCallingManager existant → exécute les outils Java et MCP
              ├─ 2. ToolResultProcessor → mesure le dernier lot
              └─ 3. ToolResultStore → conserve les textes trop longs
                        ↓
           Historique avec les aperçus et les références
                        ↓
           Modèle → grep_tool_result pour localiser une valeur
                               → read_tool_result pour lire son contexte
```

Le stockage reçoit **la représentation textuelle qu’aurait vue le modèle**. Une nouvelle lecture ne relance jamais l’outil d’origine. Un serveur MCP peut avoir réduit les données avant de les transmettre.

## Pourquoi cette frontière

| Dans Spring AI 2.1.0 | Conséquence pour la conception |
|---|---|
| [DefaultChatClient](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-client-chat/src/main/java/org/springframework/ai/chat/client/DefaultChatClient.java#L1082-L1125) accepte des objets annotés, des callbacks et des fournisseurs. [DefaultChatClientUtils](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-client-chat/src/main/java/org/springframework/ai/chat/client/DefaultChatClientUtils.java#L103-L126) résout les fournisseurs à la construction de la requête. | Les outils fournis à la volée passent par le même circuit que ceux enregistrés par défaut. Intercepter seulement les beans `ToolCallback` en manquerait. |
| Le [résolveur de Boot](https://github.com/spring-projects/spring-ai/blob/v2.1.0/auto-configurations/models/tool/spring-ai-autoconfigure-model-tool/src/main/java/org/springframework/ai/model/tool/autoconfigure/ToolCallingAutoConfiguration.java#L83-L115) exclut délibérément les fournisseurs MCP de sa collecte initiale. | Décorer le seul `ToolCallbackResolver` laisserait des trous. |
| Les callbacks MCP classiques [sync](https://github.com/spring-projects/spring-ai/blob/v2.1.0/mcp/common/src/main/java/org/springframework/ai/mcp/SyncMcpToolCallback.java#L125-L158) et [async](https://github.com/spring-projects/spring-ai/blob/v2.1.0/mcp/common/src/main/java/org/springframework/ai/mcp/AsyncMcpToolCallback.java#L125-L159) sérialisent `response.content()`. La [variante moderne](https://github.com/spring-projects/spring-ai/blob/v2.1.0/mcp/common/src/main/java/org/springframework/ai/mcp/modern/client/ModernToolCalls.java#L100-L115) inclut aussi `structuredContent` quand il existe. | Aucun client MCP spécifique à écrire. Une donnée absente de la réponse sérialisée du callback ne pourra pas être récupérée. Préserver la chaîne reçue, dériver une vue de lecture si nécessaire. |
| [DefaultToolCallingManager](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-model/src/main/java/org/springframework/ai/model/tool/DefaultToolCallingManager.java#L364-L418) appelle le callback, traite les exceptions convertibles et calcule le retour direct pour tout le lot. Il [ajoute à l’historique](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-model/src/main/java/org/springframework/ai/model/tool/DefaultToolCallingManager.java#L487-L493) le message assistant suivi d’un message de résultats. | Une seule intervention couvre toutes les réponses du lot, avec leur ordre et leurs identifiants. Le texte observé par Micrometer peut déjà contenir les données complètes. |
| [ToolCallingAdvisor en appel classique](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-client-chat/src/main/java/org/springframework/ai/chat/client/advisor/ToolCallingAdvisor.java#L198-L241) et [en streaming](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-client-chat/src/main/java/org/springframework/ai/chat/client/advisor/ToolCallingAdvisor.java#L397-L449) utilise le résultat du manager pour le prochain tour. Il conserve aussi un historique complet pour les limites d’appels. | Remplacer le message dès le retour du manager évite que l’original réapparaisse à l’itération suivante. Un traitement de la réponse finale de `ChatClient` arriverait après ces tours. |

## Intégration Spring Boot

Le [starter local](../spring-ai-starter-tool-result-store) dépend du [cœur](../spring-ai-tool-result-store) et de [l’auto-configuration](../spring-ai-autoconfigure-tool-result-store). Le [starter JDBC](../spring-ai-starter-tool-result-store-jdbc) ajoute le [stockage JDBC](../spring-ai-tool-result-store-jdbc) et le starter JDBC de Boot. Seuls les tests ont besoin du SDK MCP.

L’auto-configuration fournit un `ToolResultAdvisor.Builder` au [client standard](https://github.com/spring-projects/spring-ai/blob/v2.1.0/auto-configurations/models/chat/client/spring-ai-autoconfigure-model-chat-client/src/main/java/org/springframework/ai/model/chat/client/autoconfigure/ChatClientAutoConfiguration.java#L97-L129). Spring AI copie ce builder par requête et choisit la stratégie d’historique. `ToolResultAdvisor` étend `ToolCallingAdvisor` et ajoute les deux outils avant que la boucle capture les options. Il conserve les messages structurés de l’historique et refuse un conflit avec les noms réservés `read_tool_result` et `grep_tool_result`.

Le décorateur reste dans la boucle. Le manager de l’application conserve son type et sa [configuration native](https://github.com/spring-projects/spring-ai/blob/v2.1.0/auto-configurations/models/tool/spring-ai-autoconfigure-model-tool/src/main/java/org/springframework/ai/model/tool/autoconfigure/ToolCallingAutoConfiguration.java#L145-L200). Une reprise manuelle après confirmation via ce manager échappe au traitement. Désactiver l’enregistrement automatique de l’advisor retire aussi les deux outils.

Les deux callbacks partagent la portée d’accès de la requête. Le processeur retrouve le lecteur par type dans les options, y compris après un changement de thread. L’identité de stockage ne transite pas dans `ToolContext`, dont le [convertisseur MCP par défaut](https://github.com/spring-projects/spring-ai/blob/v2.1.0/mcp/common/src/main/java/org/springframework/ai/mcp/ToolContextToMcpMetaConverter.java#L46-L59) transmet presque toutes les entrées au serveur.

## Budgets

Une réponse assistant peut demander plusieurs appels. Les résultats correspondants forment un **lot**. Les plafonds s’appliquent au texte produit par les outils, avant l’encodage réseau propre au fournisseur. Les instructions, outils déclarés, messages précédents et éventuels médias restent à comptabiliser séparément.

1. Le manager exécute le lot. Un lot entièrement direct repart tel quel au client. Un lot mixte est traité dès lors que Spring AI décide de le renvoyer au modèle.
2. Le processeur mesure les résultats textuels avec `TokenCountEstimator`. Il réserve d’abord la place des références pour les résultats qui dépassent le plafond individuel. Si le lot reste trop gros, il réduit les pages de lecture ou de recherche, puis sélectionne les autres résultats par taille décroissante. Il ne commence à écrire qu’une fois le lot compatible avec le budget. Cette priorité conserve les réponses aux actions en cas de panne du stockage quand une page redemandable suffit à libérer le budget. Par exemple, trois résultats de 3 000 tokens dépassent ensemble le plafond de 8 192. En remplacer un par un aperçu de 128 tokens au plus laisse au maximum 6 128 tokens.
3. Il recalcule le coût de chaque enveloppe JSON sérialisée avec son identifiant et ses caractères échappés. Si le stockage échoue, l’extrait affiche `recoverable: false`, sans référence. Si cet avis libère assez de place, une réponse suivante peut rester intacte.
4. Le processeur reconstruit uniquement le dernier message en préservant ses métadonnées et les [parties structurées](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-model/src/main/java/org/springframework/ai/chat/messages/part/ToolResultPart.java#L27-L91). L’ordre reste stable même si des identifiants sont absents ou répétés. Le [builder de message](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-model/src/main/java/org/springframework/ai/chat/messages/ToolResponseMessage.java#L186-L216) ajoute les parties à la liste, donc la reconstruction démarre avec un builder vide.
5. Les lectures sont déjà plafonnées et ne sont jamais réarchivées. Si trop de pages sont demandées ensemble, le processeur peut demander au modèle de réduire le parallélisme. Si les références seules dépassent le budget, il lève une exception explicite. À ce stade les outils ont déjà été exécutés.

### Pourquoi ces plafonds ?

Le seuil individuel de 4 096 tokens et celui de 8 192 par lot permettent de renvoyer directement deux résultats de taille maximale. Ils limitent aussi le cumul des réponses parallèles. Ce sont des points de départ configurables. Les [tests aux limites](benchmarks.md#offload-thresholds-and-page-size) confirment qu’une réponse seule de 4 096 tokens reste intacte et que celle de 4 097 déclenche une écriture.

Sur les trois manifestes de six lignes, le texte sérialisé représentait 166 à 167 tokens. Aucune écriture ni relecture n’a eu lieu. Les définitions des deux outils ont ajouté en moyenne 560 tokens d’entrée sur les deux appels au modèle. Augmenter le seuil ne supprime pas ce coût.

L’aperçu de 128 tokens limite le texte répété dans les tours suivants. Dans 80 essais déterministes, il a réduit l’entrée estimée de 14 à 26 % par rapport à 512 tokens, à taille de page constante. Pour récupérer les 50 premières lignes de chacun des trois manifestes de 300 lignes, il a fallu une lecture avec les pages de 2 048 tokens et sept avec celles de 256. Une recherche ciblée peut suffire pour un identifiant.

## Accès aux résultats

Le modèle peut localiser plusieurs occurrences littérales avec `grep_tool_result` ou aller directement à la première avec `read_tool_result` et une `query`. Les deux appels limitent le parcours à `max-scan-chars` positions de départ, par défaut 1 048 576 unités UTF-16. Si la limite interrompt la recherche, il faut redonner la même requête avec le `nextOffset` obtenu. Une fois la valeur trouvée, la lecture continue sans filtre. Le [guide des outils](../README.md#find-a-match-and-read-its-context) détaille les réponses. Le [comparatif des agents](../research/agent-tool-outputs.md) explique le choix de positions dans le texte pour les documents JSON sur une seule ligne.

Le lecteur et la recherche rejettent les arguments de plus de 65 536 unités UTF-16 avant l’analyse du JSON. Lors d’une écriture réussie, un lecteur associé à un `SearchableToolResultStore` mémorise la longueur du résultat. Il garde au plus 256 longueurs pour la requête en cours. PostgreSQL peut alors vérifier que les positions UTF-16 correspondent aux octets UTF-8 et exécuter une recherche littérale bornée dans une seule requête SQL. Le [guide PostgreSQL](postgresql.md#search-a-stored-result) détaille les conditions et le retour au parcours Java.

Pour le parcours Java, un premier filtre cherche les huit dernières unités des motifs plus longs que huit lorsque la fenêtre complète tient dans la limite. Sans ce suffixe, aucun début de motif ne peut réussir dans la fenêtre. Pour un motif de 32 unités UTF-16 au plus, le scanner utilise `StringBuilder.indexOf` si la fenêtre entière est dans la limite de recherche. Pour un motif plus long ou une limite au milieu de la fenêtre, il utilise Knuth-Morris-Pratt. Le scanner conserve le chevauchement nécessaire pour trouver les motifs à cheval sur deux blocs.

Pour chaque requête, le lecteur garde au plus 256 positions pour l’ensemble des résultats bruts. Il retient les positions de reprise, les occurrences de recherche et un point de repère toutes les 65 536 unités UTF-16 pendant un parcours. Il décale les repères qui tomberaient au milieu d’une paire de substituts. Il associe chaque décalage UTF-16 à sa position en octets UTF-8 et à la clé de stockage. Une position connue permet de relire une occurrence en une seule tranche. Le stockage vérifie la clé et l’expiration à chaque ouverture et ne transmet jamais les octets d’une autre portée. En cas de saut ou de remplacement du repère par un appel concurrent, le lecteur repart de la position antérieure la plus proche pour cette clé, ou du début.

Le stockage sur disque encode le texte progressivement en UTF-8 dans le fichier temporaire, après l’en-tête d’expiration. JDBC prépare un tableau UTF-8 avant de demander une connexion et utilise `SqlBinaryValue` pour transmettre un flux de longueur connue. Cela évite au pilote PostgreSQL de recopier le tableau. La chaîne initiale reste en mémoire pendant l’écriture dans les deux cas.

Sur disque, le lecteur positionne un canal après l’en-tête d’expiration. Sur JDBC, il demande un `SUBSTRING` pour une page ou un premier bloc de 64 Kio suivi de blocs de 256 Kio pour un parcours. Les blocs suivants réduisent le nombre de requêtes sur les grands résultats, au prix d’une éventuelle lecture supplémentaire après la dernière occurrence utile. Chaque nouvelle tranche vérifie l’expiration. L’initialisation PostgreSQL intégrée applique [postgresql.sql](../spring-ai-tool-result-store-jdbc/src/main/resources/io/github/mattserra06/ai/toolresult/jdbc/postgresql.sql) après le schéma commun. `STORAGE EXTERNAL` évite la décompression répétée des nouveaux résultats volumineux au prix d’un espace disque supérieur. Pour une base gérée par migration, planifier la première modification de colonne avec le propriétaire de la table et un verrou exclusif.

Avec un JSON Pointer, Jackson analyse directement le flux UTF-8, vérifie aussi la suite du document et matérialise la valeur sélectionnée à chaque appel. Les offsets sont relatifs à cette vue et restent séparés des positions brutes. Ni ce travail, ni le coût initial d’un saut, ni la lecture anticipée du flux n’entrent dans `max-scan-chars`. Préférer un champ précis ou une recherche brute sur les très grandes réponses.

## Portée et durée de conservation

Le magasin utilise une clé SHA-256 dérivée d’une portée serveur et d’un UUID aléatoire. Le modèle ne voit que l’UUID. Par défaut, une nouvelle portée est créée à chaque appel du client. L’expiration vaut une heure, même si le fichier ou l’enregistrement existe encore jusqu’au passage du nettoyage. Le premier passage est programmé après l’initialisation des singletons, puis à intervalle fixe après la fin de chaque passage.

Pour autoriser les tours suivants, enregistrer un `ToolResultScopeResolver` fondé sur une conversation dont l’accès a déjà été vérifié côté application. Une valeur publique comme le seul nom de l’utilisateur ou un champ arbitraire transmis par le modèle ne suffit pas. Respecter les mêmes règles sur toutes les instances qui partagent PostgreSQL. Passer la portée par les paramètres de l’advisor. Spring AI peut transmettre les valeurs de `toolContext` à un serveur MCP.

Les données sont conservées en clair. Restreindre les droits du compte système ou SQL et ajuster la durée de conservation aux données des outils. Le stockage de fichiers écrit d’abord un fichier temporaire privé puis le renomme de façon atomique. PostgreSQL stocke le texte UTF-8 en `BYTEA`, ce qui permet aussi les caractères nuls. Le nettoyage fixe une date limite au début du passage et supprime les résultats expirés de toute la table dédiée, par lots de 1 000 lignes par défaut. Chaque lot valide sa propre transaction en l’absence de transaction englobante. Une écriture JDBC participe à la transaction Spring en cours. Un rollback annule aussi les références créées. Un point de sauvegarde protège la transaction métier en cas d’erreur SQL ordinaire.

## Mesures

Si Spring Boot peut choisir un `MeterRegistry`, `ToolResultMetrics` mesure les écritures, lectures et recherches, les erreurs de stockage, la longueur enregistrée et la réduction estimée du texte. Les [métriques](../README.md#metrics) ne contiennent ni données, ni références, ni noms d’outils. Une panne de collecte ne doit pas masquer un résultat enregistré. Pour calculer le coût réel, le [protocole des essais](benchmarks.md#agent-benchmark-with-and-without-storage) additionne les compteurs du fournisseur sur tous les tours, y compris les lectures et écritures du cache.

## Périmètre technique

- Les outils exécutés côté fournisseur, les appels directs au SDK MCP ou à `ToolCallback.call` et les managers créés hors de Spring échappent au branchement Boot. Le [guide](../README.md) montre comment brancher un client manuel.
- Le processeur prend en charge les résultats à une partie texte, notamment le JSON sérialisé par les callbacks MCP. Il préserve les résultats multimédias composites sans les compter. Le contenu peut être visible dans les observations Spring AI avant traitement.
- Tool Search [reconstruit ses callbacks à chaque tour](https://github.com/spring-projects/spring-ai/blob/v2.1.0/advisors/spring-ai-tool-search-advisor/src/main/java/org/springframework/ai/chat/client/advisor/toolsearch/ToolSearchToolCallingAdvisor.java#L242-L271) et [relit sa réponse comme une liste de noms](https://github.com/spring-projects/spring-ai/blob/v2.1.0/advisors/spring-ai-tool-search-advisor/src/main/java/org/springframework/ai/chat/client/advisor/toolsearch/ToolSearchToolCallingAdvisor.java#L291-L320). Le builder de Tool Search, comme tout builder d’advisor d’outils fourni par l’application, prend la priorité sur cette intégration. Si un advisor retire le lecteur des options, le processeur laisse le lot intact pour éviter une référence inutilisable.
- La réponse est déjà en mémoire lors de la mesure. L’estimateur JTokkit standard travaille par fenêtres Unicode sur les grandes chaînes. Au premier dépassement du plafond individuel, le processeur archive le résultat entier. Si le comptage est partiel, l’aperçu indique une borne inférieure sur l’estimation par fenêtres (`estimatedTokensAtLeast`) et la longueur mesurée (`countedChars`). Le processeur peut réutiliser le coût de la dernière page quand le manager lui renvoie la même chaîne Java. Une référence faible évite de prolonger la vie du contenu. Le [profil mémoire](token-counting.md) mesure les écarts de comptage. Le plafond de tokens protège la fenêtre du modèle. Pour contenir la mémoire JVM, paginer aussi les données à la source.

## Vérification

Les [tests de boucle](../spring-ai-autoconfigure-tool-result-store/src/test/java/io/github/mattserra06/ai/toolresult/autoconfigure/ChatClientIntegrationTests.java) exercent l’advisor et le manager Spring AI avec un modèle déterministe et un vrai `SyncMcpToolCallback` relié à un client MCP simulé. Ils vérifient l’appel classique et le streaming, la relecture d’une valeur au milieu, le retour direct et le lot mixte. Les tests de stockage et de démarrage couvrent les fichiers, H2 et PostgreSQL. Un [test MCP](../spring-ai-autoconfigure-tool-result-store/src/test/java/io/github/mattserra06/ai/toolresult/autoconfigure/McpToolResultIntegrationTests.java) démarre un serveur dans une JVM distincte et utilise un vrai client sur les entrées et sorties standard. Le modèle déterministe enchaîne la recherche et la lecture de la deuxième occurrence. Les fournisseurs de modèles distants et le transport HTTP restent hors de cette suite.
