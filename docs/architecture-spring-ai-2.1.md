# Spring AI Tool Result Store — intégration avec Spring AI 2.1

Le [guide de démarrage](../README.md) décrit les deux starters. Ce document détaille le comportement vérifié avec Spring AI 2.1.0, Spring Boot 4.2.0 et Java 21.

## Parcours d’une requête

```text
ChatClient.Builder configuré par Spring Boot
  └─ ToolResultAdvisor (spécialisation de ToolCallingAdvisor)
      └─ ajoute read_tool_result puis pilote la boucle du modèle
          └─ ToolResultStoringManager
              ├─ 1. ToolCallingManager existant → exécute les outils Java et MCP
              ├─ 2. ToolResultProcessor → mesure le dernier lot
              └─ 3. ToolResultStore → conserve les textes trop longs
                        ↓
           Historique avec les aperçus et les références
                        ↓
           Modèle → read_tool_result si une donnée manque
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

L’auto-configuration fournit un `ToolResultAdvisor.Builder` au [client standard](https://github.com/spring-projects/spring-ai/blob/v2.1.0/auto-configurations/models/chat/client/spring-ai-autoconfigure-model-chat-client/src/main/java/org/springframework/ai/model/chat/client/autoconfigure/ChatClientAutoConfiguration.java#L97-L129). Spring AI copie ce builder par requête et choisit la stratégie d’historique. `ToolResultAdvisor` étend `ToolCallingAdvisor` et ajoute le lecteur avant que la boucle capture les options. Il conserve les messages structurés de l’historique et refuse un conflit avec le nom réservé `read_tool_result`.

Le décorateur reste dans la boucle. Le manager de l’application conserve son type et sa [configuration native](https://github.com/spring-projects/spring-ai/blob/v2.1.0/auto-configurations/models/tool/spring-ai-autoconfigure-model-tool/src/main/java/org/springframework/ai/model/tool/autoconfigure/ToolCallingAutoConfiguration.java#L145-L200). Une reprise manuelle après confirmation via ce manager échappe au traitement. Désactiver l’enregistrement automatique de l’advisor retire aussi le lecteur.

Le callback porte la portée d’accès de la requête. Le processeur le retrouve par type dans les options, y compris après un changement de thread. L’identité de stockage ne transite pas dans `ToolContext`, dont le [convertisseur MCP par défaut](https://github.com/spring-projects/spring-ai/blob/v2.1.0/mcp/common/src/main/java/org/springframework/ai/mcp/ToolContextToMcpMetaConverter.java#L46-L59) transmet presque toutes les entrées au serveur.

## Budgets

Une réponse assistant peut demander plusieurs appels. Les résultats correspondants forment un **lot**. Les plafonds s’appliquent au texte produit par les outils, avant l’encodage réseau propre au fournisseur. Les instructions, outils déclarés, messages précédents et éventuels médias restent à comptabiliser séparément.

1. Le manager exécute le lot. Un lot entièrement direct repart tel quel au client. Un lot mixte est traité dès lors que Spring AI décide de le renvoyer au modèle.
2. Le processeur mesure les résultats textuels avec `TokenCountEstimator`. Il traite les plus gros d’abord, en respectant les limites individuelle et collective. Par exemple, trois résultats de 3 000 tokens dépassent ensemble le plafond de 8 192. En remplacer un par un aperçu de 512 tokens au plus laisse au maximum 6 512 tokens.
3. Il recalcule le coût de chaque enveloppe JSON sérialisée avec son identifiant et ses caractères échappés. Si le stockage échoue, l’extrait affiche `recoverable: false`, sans référence.
4. Le processeur reconstruit uniquement le dernier message en préservant ses métadonnées et les [parties structurées](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-model/src/main/java/org/springframework/ai/chat/messages/part/ToolResultPart.java#L27-L91). L’ordre reste stable même si des identifiants sont absents ou répétés. Le [builder de message](https://github.com/spring-projects/spring-ai/blob/v2.1.0/spring-ai-model/src/main/java/org/springframework/ai/chat/messages/ToolResponseMessage.java#L186-L216) ajoute les parties à la liste, donc la reconstruction démarre avec un builder vide.
5. Les lectures sont déjà plafonnées et ne sont jamais réarchivées. Si trop de pages sont demandées ensemble, le processeur peut demander au modèle de réduire le parallélisme. Si les références seules dépassent le budget, il lève une exception explicite. À ce stade les outils ont déjà été exécutés.

## Portée et durée de conservation

Le magasin utilise une clé SHA-256 dérivée d’une portée serveur et d’un UUID aléatoire. Le modèle ne voit que l’UUID. Par défaut, une nouvelle portée est créée à chaque appel du client. L’expiration vaut une heure, même si le fichier ou l’enregistrement existe encore jusqu’au passage du nettoyage.

Pour autoriser les tours suivants, enregistrer un `ToolResultScopeResolver` fondé sur une conversation dont l’accès a déjà été vérifié côté application. Une valeur publique comme le seul nom de l’utilisateur ou un champ arbitraire transmis par le modèle ne suffit pas. Respecter les mêmes règles sur toutes les instances qui partagent PostgreSQL.

Les données sont conservées en clair. Restreindre les droits du compte système ou SQL et ajuster la durée de conservation aux données des outils. Le stockage de fichiers écrit d’abord un fichier temporaire privé puis le renomme de façon atomique. PostgreSQL stocke le texte UTF-8 en `BYTEA`, ce qui permet aussi les caractères nuls. Le nettoyage traite les résultats expirés de toute la table dédiée. Une écriture JDBC participe à la transaction Spring en cours. Un rollback annule aussi les références créées. Un point de sauvegarde protège la transaction métier en cas d’erreur SQL ordinaire.

## Périmètre technique

- Les outils exécutés côté fournisseur, les appels directs au SDK MCP ou à `ToolCallback.call` et les managers créés hors de Spring échappent au branchement Boot. Le [guide](../README.md) montre comment brancher un client manuel.
- Le processeur prend en charge les résultats à une partie texte, notamment le JSON sérialisé par les callbacks MCP. Il préserve les résultats multimédias composites sans les compter. Le contenu peut être visible dans les observations Spring AI avant traitement.
- Tool Search [reconstruit ses callbacks à chaque tour](https://github.com/spring-projects/spring-ai/blob/v2.1.0/advisors/spring-ai-tool-search-advisor/src/main/java/org/springframework/ai/chat/client/advisor/toolsearch/ToolSearchToolCallingAdvisor.java#L242-L271) et [relit sa réponse comme une liste de noms](https://github.com/spring-projects/spring-ai/blob/v2.1.0/advisors/spring-ai-tool-search-advisor/src/main/java/org/springframework/ai/chat/client/advisor/toolsearch/ToolSearchToolCallingAdvisor.java#L291-L320). Le builder de Tool Search, comme tout builder d’advisor d’outils fourni par l’application, prend la priorité sur cette intégration. Si un advisor retire le lecteur des options, le processeur laisse le lot intact pour éviter une référence inutilisable.
- La réponse est déjà en mémoire lors de la mesure. Le lecteur conserve la dernière correspondance entre décalage UTF-16 et position UTF-8. Les lectures brutes consécutives utilisent une fenêtre bornée sur disque ou un `SUBSTRING` en SQL. Une recherche, un saut ou une sélection JSON peuvent recharger le contenu complet. Le plafond de tokens protège la fenêtre du modèle. Pour contenir la mémoire JVM, paginer aussi les données à la source.

## Vérification

Les [tests de boucle](../spring-ai-autoconfigure-tool-result-store/src/test/java/io/github/mattserra06/ai/toolresult/autoconfigure/ChatClientIntegrationTests.java) exercent l’advisor et le manager Spring AI avec un modèle déterministe et un vrai `SyncMcpToolCallback` relié à un client MCP simulé. Ils vérifient l’appel classique et le streaming, la relecture d’une valeur au milieu, le retour direct et le lot mixte. Les tests de stockage et de démarrage couvrent les fichiers, H2 et PostgreSQL. Le protocole réseau MCP et les fournisseurs de modèles distants ne font pas partie des tests.
