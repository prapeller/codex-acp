package io.github.prapeller.codexacp;

import com.intellij.ide.util.PropertiesComponent;
import javax.swing.*;
import javax.swing.border.TitledBorder;
import java.awt.Component;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Collectors;

final class AcpSettingsLanguage {
    private static final String KEY = "codexAcp.settings.language";
    private static final String[] LANGUAGES = {"EN (English)", "RU (Русский)", "ZH (简体中文)", "DE (Deutsch)", "FR (Français)"};
    private static final Map<String, String[]> TEXT = new HashMap<>();
    private final ArrayList<Runnable> updates = new ArrayList<>();
    private static volatile int language;

    static {
        String saved = PropertiesComponent.getInstance().getValue(KEY, "EN");
        for (int i = 0; i < LANGUAGES.length; i++) {
            if (LANGUAGES[i].startsWith(saved + " ")) language = i;
        }
        // English source text followed by Russian, Simplified Chinese, German and French.
        for (String line : """
                Save to User Config|Сохранить в конфигурацию пользователя|保存到用户配置|In Benutzerkonfiguration speichern|Enregistrer dans la configuration utilisateur
                Open Source File|Открыть исходный файл|打开源文件|Quelldatei öffnen|Ouvrir le fichier source
                Outgoing request|Исходящий запрос|发出的请求|Ausgehende Anfrage|Requête envoyée
                Incoming response|Входящий ответ|收到的响应|Eingehende Antwort|Réponse reçue
                Prepared prompt|Подготовленный промпт|预处理提示词|Vorbereiteter Prompt|Invite préparée
                WebSocket warmup context|Контекст прогрева WebSocket|WebSocket 预热上下文|WebSocket-Aufwärmkontext|Contexte initial WebSocket
                Previous|Назад|上一页|Zurück|Précédent
                Next|Далее|下一页|Weiter|Suivant
                Raw formatting|Исходный формат|原始格式|Originalformat|Format brut
                Refresh|Обновить|刷新|Aktualisieren|Actualiser
                Context|Контекст|上下文|Kontext|Contexte
                Requests|Запросы|请求|Anfragen|Requêtes
                Maximize Settings|Развернуть настройки|最大化设置|Einstellungen maximieren|Agrandir les paramètres
                Close Settings|Закрыть настройки|关闭设置|Einstellungen schließen|Fermer les paramètres
                Codex ACP Settings|Настройки Codex ACP|Codex ACP 设置|Codex ACP-Einstellungen|Paramètres de Codex ACP
                Restore Settings Size|Восстановить размер окна|还原窗口大小|Fenstergröße wiederherstellen|Restaurer la taille
                Generate chat titles with the model|Поручать модели создание заголовков чатов|让模型生成聊天标题|Chattitel vom Modell erstellen lassen|Générer les titres des discussions avec le modèle
                Ask the model for next-message suggestions|Запрашивать у модели варианты следующего сообщения|让模型建议下一条消息|Vorschläge für die nächste Nachricht anfordern|Demander au modèle des suggestions de prochain message
                Record model requests and responses|Записывать запросы и ответы модели|记录模型请求和响应|Modellanfragen und Antworten aufzeichnen|Enregistrer les requêtes et réponses du modèle
                Apply|Применить|应用|Anwenden|Appliquer
                An extra model request names a new chat. With this off, the title comes from the first message.|Для названия нового чата отправляется отдельный запрос к модели. При выключенной галочке название берётся из первого сообщения.|通过额外的模型请求为新聊天命名。关闭后，标题取自第一条消息。|Eine zusätzliche Modellanfrage benennt den neuen Chat. Bei deaktivierter Option stammt der Titel aus der ersten Nachricht.|Une requête supplémentaire au modèle donne un titre à la nouvelle discussion. Si l’option est désactivée, le titre est tiré du premier message.
                An extra model request suggests what you could ask next.|Отдельный запрос к модели помогает предложить, что спросить дальше.|通过额外的模型请求获取后续提问建议。|Eine zusätzliche Modellanfrage liefert Vorschläge für die nächste Frage.|Une requête supplémentaire au modèle produit des suggestions pour votre prochaine question.
                • After sending a message, open Requests to see what was sent to the model and the reported token count.|• Отправьте сообщение и откройте «Запросы», чтобы посмотреть, что ушло модели и сколько токенов занял запрос по данным провайдера.|• 发送消息后，打开“请求”查看发给模型的内容及服务商报告的令牌数。|• Öffnen Sie nach dem Senden einer Nachricht „Anfragen“. Dort sehen Sie den an das Modell gesendeten Inhalt und die gemeldete Tokenzahl.|• Après avoir envoyé un message, ouvrez Requêtes pour voir le contenu envoyé au modèle et le nombre de jetons indiqué.
                • Recordings are stored locally. They can contain instructions, file contents, attachments and tool output.|• Записи хранятся локально. В них могут быть инструкции, содержимое файлов, вложения и вывод инструментов.|• 记录保存在本地，可能包含指令、文件内容、附件和工具输出。|• Aufzeichnungen werden lokal gespeichert. Sie können Anweisungen, Dateiinhalte, Anhänge und Werkzeugausgaben enthalten.|• Les enregistrements sont conservés localement. Ils peuvent contenir des consignes, le contenu de fichiers, des pièces jointes et les résultats des outils.
                • Context. Open the latest recorded request as JSON. Change options and click Diff to compare with the applied settings.|• Контекст. Откройте последний записанный запрос как JSON. Измените настройки и нажмите Diff, чтобы сравнить с применёнными.|• 上下文。以 JSON 打开最近记录的请求。更改选项并点击 Diff，与已应用的设置比较。|• Kontext. Öffnen Sie die letzte Aufzeichnung als JSON. Ändern Sie Optionen und vergleichen Sie sie per Diff mit den angewandten Einstellungen.|• Contexte. Ouvrez la dernière requête enregistrée en JSON. Modifiez les options et cliquez sur Diff pour les comparer aux réglages appliqués.
                • OpenAI. If you change this option, Apply reconnects the current chat and clears its request log.|• OpenAI. Если изменить эту настройку и нажать «Применить», текущий чат переподключится, а его журнал запросов очистится.|• OpenAI。更改此选项并点击“应用”会重新连接当前聊天并清空其请求日志。|• OpenAI. Wenn Sie diese Option ändern und auf „Anwenden“ klicken, wird der aktuelle Chat neu verbunden und sein Anfrageprotokoll geleert.|• OpenAI. Si vous modifiez cette option et cliquez sur Appliquer, la discussion en cours est reconnectée et son journal des requêtes est effacé.
                Preferences saved. Click Apply again when the chat is idle to reconnect.|Сохранено. Когда чат освободится, снова нажмите «Применить» для переподключения.|已保存。聊天空闲时再次点击“应用”以重新连接。|Gespeichert. Nach Ende der Antwort erneut „Anwenden“ wählen, um die Verbindung zu erneuern.|Enregistré. Cliquez à nouveau sur Appliquer après la réponse pour vous reconnecter.
                Preferences saved.|Настройки сохранены.|设置已保存。|Einstellungen gespeichert.|Paramètres enregistrés.
                Config file unavailable.|Файл конфигурации недоступен.|配置文件不可用。|Konfigurationsdatei nicht verfügbar.|Fichier de configuration indisponible.
                Key path|Путь к ключу|键路径|Schlüsselpfad|Chemin de la clé
                JSON value|Значение JSON|JSON 值|JSON-Wert|Valeur JSON
                Feature|Функция|功能|Funktion|Fonctionnalité
                Open User Config|Открыть настройки пользователя|打开用户配置|Benutzerkonfiguration öffnen|Ouvrir la configuration utilisateur
                User config file unavailable.|Конфигурация пользователя недоступна.|用户配置不可用。|Benutzerkonfiguration nicht verfügbar.|Configuration utilisateur indisponible.
                Open a chat to read its Codex configuration.|Откройте чат для просмотра конфигурации Codex.|打开聊天以查看 Codex 配置。|Chat öffnen, um die Codex-Konfiguration zu lesen.|Ouvrez une discussion pour consulter la configuration de Codex.
                Reading Codex configuration…|Чтение конфигурации Codex…|正在读取 Codex 配置…|Codex-Konfiguration wird gelesen…|Lecture de la configuration de Codex…
                Effective Codex configuration|Действующая конфигурация Codex|生效的 Codex 配置|Wirksame Codex-Konfiguration|Configuration effective de Codex
                Setting origins|Источники настроек|设置来源|Quellen der Einstellungen|Origine des paramètres
                Available features|Доступные функции|可用功能|Verfügbare Funktionen|Fonctionnalités disponibles
                Managed requirements|Требования администратора|管理要求|Verwaltete Vorgaben|Exigences administrées
                ACP session overrides|Переопределения сеанса ACP|ACP 会话覆盖项|ACP-Sitzungsvorgaben|Remplacements de la session ACP
                Current chat controls|Параметры текущего чата|当前聊天设置|Aktuelle Chateinstellungen|Paramètres de la discussion
                Changes target the user config. Workspace overrides and managed requirements can take precedence.|Изменения сохраняются в настройках пользователя. Настройки проекта и требования администратора могут иметь приоритет.|更改将写入用户配置。工作区设置和管理要求可能优先。|Änderungen gelten für die Benutzerkonfiguration. Arbeitsbereich und Verwaltungsvorgaben können Vorrang haben.|Les modifications ciblent la configuration utilisateur. Les réglages du projet et les règles administrées peuvent prévaloir.
                Enter a key path and a JSON value.|Укажите путь к ключу и значение JSON.|输入键路径和 JSON 值。|Schlüsselpfad und JSON-Wert eingeben.|Saisissez le chemin de la clé et la valeur JSON.
                Enter a valid JSON value.|Введите корректное значение JSON.|请输入有效的 JSON 值。|Gültigen JSON-Wert eingeben.|Saisissez une valeur JSON valide.
                Select a value under config to edit it.|Чтобы изменить значение, выберите его в разделе config.|选择 config 下的值进行编辑。|Zum Bearbeiten einen Wert unter config auswählen.|Sélectionnez une valeur sous config pour la modifier.
                Expand branches and select a key to edit its value.|Раскройте ветки дерева и выберите ключ, чтобы изменить значение.|展开树的分支并选择键以编辑其值。|Äste aufklappen und einen Schlüssel auswählen, um seinen Wert zu bearbeiten.|Dépliez les branches et sélectionnez une clé pour modifier sa valeur.
                Shows where each effective value comes from.|Показывает, из какого источника взято каждое действующее значение.|Shows where each effective value comes from.|Shows where each effective value comes from.|Shows where each effective value comes from.
                Features reported by Codex and their current status.|Список функций, которые сообщает Codex, и их текущее состояние.|Features reported by Codex and their current status.|Features reported by Codex and their current status.|Features reported by Codex and their current status.
                Restrictions imposed by your administrator.|Ограничения, заданные администратором.|Restrictions imposed by your administrator.|Restrictions imposed by your administrator.|Restrictions imposed by your administrator.
                Overrides passed by ACP when starting Codex.|Настройки, которые ACP передаёт при запуске Codex.|Overrides passed by ACP when starting Codex.|Overrides passed by ACP when starting Codex.|Overrides passed by ACP when starting Codex.
                Settings selected for the current chat.|Настройки, выбранные для текущего чата.|Settings selected for the current chat.|Settings selected for the current chat.|Settings selected for the current chat.
                Values and metadata from this configuration layer.|Значения и служебные сведения из выбранного источника настроек.|Values and metadata from this configuration layer.|Values and metadata from this configuration layer.|Values and metadata from this configuration layer.
                Default model for new sessions.|Модель по умолчанию для новых сеансов.|Default model for new sessions.|Default model for new sessions.|Default model for new sessions.
                When Codex asks for approval to run a command.|Когда Codex запрашивает разрешение на выполнение команды.|When Codex asks for approval to run a command.|When Codex asks for approval to run a command.|When Codex asks for approval to run a command.
                How much reasoning the model uses by default.|Уровень рассуждения модели по умолчанию.|How much reasoning the model uses by default.|How much reasoning the model uses by default.|How much reasoning the model uses by default.
                Flags that enable or disable Codex capabilities.|Переключатели возможностей Codex.|Flags that enable or disable Codex capabilities.|Flags that enable or disable Codex capabilities.|Flags that enable or disable Codex capabilities.
                Controls whether Codex can use memories from previous sessions.|Разрешает Codex использовать воспоминания из предыдущих сеансов.|Controls whether Codex can use memories from previous sessions.|Controls whether Codex can use memories from previous sessions.|Controls whether Codex can use memories from previous sessions.
                Appearance and behavior of the Codex desktop app.|Внешний вид и поведение настольного приложения Codex.|Appearance and behavior of the Codex desktop app.|Appearance and behavior of the Codex desktop app.|Appearance and behavior of the Codex desktop app.
                Controls whether Codex saves prompt history.|Определяет, сохраняет ли Codex историю запросов.|Controls whether Codex saves prompt history.|Controls whether Codex saves prompt history.|Controls whether Codex saves prompt history.
                Files and directories Codex uses to locate the project root.|Файлы и каталоги, по которым Codex определяет корень проекта.|Files and directories Codex uses to locate the project root.|Files and directories Codex uses to locate the project root.|Files and directories Codex uses to locate the project root.
                Description unavailable for this key.|Описание этого ключа недоступно.|Description unavailable for this key.|Description unavailable for this key.|Description unavailable for this key.
                Saving configuration…|Сохранение конфигурации…|Saving configuration…|Saving configuration…|Saving configuration…
                Save|Сохранить|Save|Save|Save
                Clear List|Очистить список|清空列表|Liste leeren|Vider la liste
                Time|Время|时间|Zeit|Heure
                Model|Модель|模型|Modell|Modèle
                Purpose|Цель|用途|Zweck|Objet
                Status|Статус|状态|Status|État
                Input|Вход|输入|Eingabe|Entrée
                Output|Выход|输出|Ausgabe|Sortie
                Cached input|Вход из кэша|缓存输入|Cache-Eingabe|Entrée en cache
                Estimate|Оценка|估算|Schätzung|Estimation
                Conversation|Диалог|对话|Unterhaltung|Conversation
                Receiving|Получение|接收中|Empfang läuft|Réception en cours
                Incomplete|Не завершён|未完成|Unvollständig|Incomplète
                Request metadata and token usage|Метаданные запроса и расход токенов|请求元数据和令牌用量|Anfragemetadaten und Tokenverbrauch|Métadonnées de la requête et consommation de jetons
                Totals for listed requests|Итого по запросам в списке|列表请求用量合计|Summen für angezeigte Anfragen|Totaux des requêtes affichées
                %d / %d requests report input and output totals|Вход и выход указаны для %d из %d запросов|%d / %d 个请求报告了输入和输出总量|%d / %d Anfragen melden Eingabe- und Ausgabesummen|%d / %d requêtes indiquent les totaux d’entrée et de sortie
                Input %s · Uncached %s · Cached %s|Вход %s · Без кэша %s · Из кэша %s|输入 %s · 未缓存 %s · 缓存命中 %s|Eingabe %s · Ohne Cache %s · Aus Cache %s|Entrée %s · Sans cache %s · Depuis le cache %s
                Output %s · Uncached %s · Cached %s · Reasoning %s|Выход %s · Без кэша %s · Из кэша %s · Рассуждение %s|输出 %s · 未缓存 %s · 缓存命中 %s · 推理 %s|Ausgabe %s · Ohne Cache %s · Aus Cache %s · Schlussfolgerung %s|Sortie %s · Sans cache %s · Depuis le cache %s · Raisonnement %s
                A dash means no count was reported. ≥ marks a partial sum.|Прочерк означает, что данных нет. Знак ≥ отмечает неполную сумму.|短横线表示未报告用量。≥ 表示部分合计。|Ein Strich steht für fehlende Daten. ≥ kennzeichnet eine Teilsumme.|Un tiret indique une valeur indisponible. ≥ indique un total partiel.
                Uncached input includes tokens written to the prompt cache.|Вход без кэша включает токены, записанные в кэш промпта.|未缓存的输入包括写入提示词缓存的令牌。|Eingabe ohne Cache umfasst auch Token, die in den Prompt-Cache geschrieben wurden.|L’entrée sans cache comprend les jetons écrits dans le cache de l’invite.
                Reasoning tokens are part of output. OpenAI reports cache hits for input.|Токены рассуждения входят в выход. OpenAI сообщает попадания в кэш для входа.|推理令牌计入输出。OpenAI 报告输入的缓存命中。|Schlussfolgerungstoken gehören zur Ausgabe. OpenAI meldet Cache-Treffer für die Eingabe.|Les jetons de raisonnement font partie de la sortie. OpenAI indique les accès au cache pour l’entrée.
                Uses current Standard API token rates in USD. Subscription charges and tool fees are outside this estimate.|Расчёт использует текущие стандартные тарифы API на токены в долларах США. Подписка и плата за инструменты в оценку не входят.|按当前标准 API 令牌美元价格估算。估算不含订阅费用和工具费用。|Berechnet nach aktuellen Standard-API-Tokenpreisen in USD. Abo- und Werkzeuggebühren sind ausgenommen.|Calcul selon les tarifs standard actuels de l’API en dollars américains. Les frais d’abonnement et d’outils sont exclus.
                OpenAI API pricing|Тарифы OpenAI API|OpenAI API 价格|OpenAI-API-Preise|Tarifs de l’API OpenAI
                Loading OpenAI API prices…|Загружаем тарифы OpenAI API…|正在加载 OpenAI API 价格…|OpenAI-API-Preise werden geladen…|Chargement des tarifs de l’API OpenAI…
                OpenAI API prices unavailable|Тарифы OpenAI API недоступны|OpenAI API 价格不可用|OpenAI-API-Preise nicht verfügbar|Tarifs de l’API OpenAI indisponibles
                Standard API token estimate %s · %d / %d priced|Оценка по стандартному тарифу API %s · рассчитано %d из %d|标准 API 令牌费用估算 %s · 已计价 %d / %d|Standard-API-Tokenschätzung %s · %d / %d berechnet|Estimation standard des jetons API %s · %d / %d chiffrées
                Ollama Cloud pricing|Тарифы Ollama Cloud|Ollama Cloud 价格|Ollama-Cloud-Preise|Tarifs d’Ollama Cloud
                Loading Ollama Cloud prices…|Загружаем тарифы Ollama Cloud…|正在加载 Ollama Cloud 价格…|Ollama-Cloud-Preise werden geladen…|Chargement des tarifs d’Ollama Cloud…
                Ollama Cloud prices unavailable|Тарифы Ollama Cloud недоступны|Ollama Cloud 价格不可用|Ollama-Cloud-Preise nicht verfügbar|Tarifs d’Ollama Cloud indisponibles
                Ollama token estimate %s · %d / %d priced|Оценка стоимости токенов Ollama %s · рассчитано %d из %d|Ollama 令牌费用估算 %s · 已计价 %d / %d|Ollama-Tokenschätzung %s · %d / %d berechnet|Estimation des jetons Ollama %s · %d / %d chiffrées
                Local Ollama models have no Ollama token fee. Cloud estimates use published USD rates. ≤ marks an upper bound when cache usage is unavailable.|Ollama не взимает плату за токены локальных моделей. Оценка облачных запросов использует опубликованные тарифы в долларах США. Знак ≤ показывает верхнюю границу при отсутствии данных о кэше.|本地 Ollama 模型不收取令牌费用。云端费用按公开的美元费率估算。缺少缓存用量时，≤ 表示上限。|Für lokale Ollama-Modelle fallen keine Ollama-Tokengebühren an. Cloud-Schätzungen verwenden veröffentlichte USD-Preise. ≤ markiert die Obergrenze bei fehlenden Cache-Daten.|Ollama ne facture pas les jetons des modèles locaux. Les estimations cloud utilisent les tarifs publics en USD. ≤ indique un plafond en l’absence de données de cache.
                Input tokens / cached input tokens|Входные токены / токены из кэша|输入令牌 / 缓存的输入令牌|Eingabetoken / zwischengespeicherte Eingabetoken|Jetons d’entrée / jetons d’entrée mis en cache
                The input count includes cached tokens. A dash means the count is unavailable.|Токены из кэша входят в общее число входных токенов. Прочерк означает, что число недоступно.|输入令牌总数包含缓存的令牌。破折号表示该数值不可用。|Die Eingabetokenzahl enthält auch zwischengespeicherte Token. Ein Strich bedeutet, dass die Zahl nicht verfügbar ist.|Le nombre de jetons d’entrée inclut les jetons mis en cache. Un tiret indique que le nombre est indisponible.
                Request body|Тело запроса|请求正文|Anfrageinhalt|Corps de la requête
                Response body|Тело ответа|响应正文|Antwortinhalt|Corps de la réponse
                Open a chat to view its model requests.|Откройте чат для просмотра запросов.|打开聊天以查看请求。|Chat öffnen, um Anfragen zu sehen.|Ouvrez une discussion pour voir les requêtes.
                OpenAI trace active. Closing the chat connection removes its temporary files.|Трассировка OpenAI активна. При отключении чата временные файлы удалятся.|OpenAI 跟踪已开启。断开聊天连接将删除临时文件。|OpenAI-Aufzeichnung aktiv. Beim Trennen werden temporäre Dateien gelöscht.|Traçage OpenAI actif. La déconnexion supprime les fichiers temporaires.
                This OpenAI connection still records. Reconnect from ACP to stop and remove its temporary files.|Запись OpenAI продолжается. Переподключитесь через ACP для остановки и удаления временных файлов.|OpenAI 仍在记录。通过 ACP 重新连接以停止并删除临时文件。|OpenAI zeichnet weiter auf. Über ACP neu verbinden, um die Aufnahme zu stoppen und temporäre Dateien zu löschen.|OpenAI enregistre encore. Reconnectez-vous via ACP pour arrêter et supprimer les fichiers temporaires.
                Ollama recording active.|Запись Ollama включена.|Ollama 记录已开启。|Ollama-Aufzeichnung aktiv.|Enregistrement Ollama actif.
                Ollama recording is off.|Запись Ollama выключена.|Ollama 记录已关闭。|Ollama-Aufzeichnung aus.|Enregistrement Ollama désactivé.
                Enable recording in ACP and click Apply when the chat is idle.|Включите запись в ACP и нажмите «Применить», когда чат освободится.|在 ACP 中开启记录，聊天空闲时点击“应用”。|Aufzeichnung in ACP aktivieren und nach Ende der Antwort „Anwenden“ wählen.|Activez l’enregistrement dans ACP et cliquez sur Appliquer après la réponse.
                Loading request body…|Загрузка тела запроса…|正在加载请求正文…|Anfrageinhalt wird geladen…|Chargement du corps de la requête…
                Loading response body…|Загрузка тела ответа…|正在加载响应正文…|Antwortinhalt wird geladen…|Chargement du corps de la réponse…
                The recorded request body is empty.|Тело записанного запроса пусто.|请求正文为空。|Aufgezeichneter Inhalt ist leer.|Corps de requête vide.
                The recorded response body is empty.|Тело записанного ответа пусто.|响应正文为空。|Aufgezeichneter Antwortinhalt ist leer.|Corps de réponse vide.
                The body is unavailable or exceeded the capture limit.|Тело недоступно или превышен лимит записи.|正文不可用或超出记录限制。|Inhalt fehlt oder überschreitet das Limit.|Corps indisponible ou limite dépassée.
                Could not read the recorded body.|Не удалось прочитать тело запроса.|无法读取请求正文。|Anfrageinhalt nicht lesbar.|Lecture du corps impossible.
                Codex request failed.|Ошибка запроса Codex.|Codex 请求失败。|Codex-Anfrage fehlgeschlagen.|Échec de la requête Codex.
                Nothing to show|Нет записей|暂无记录|Keine Einträge|Aucune entrée
                Completed|Завершён|已完成|Abgeschlossen|Terminée
                Failed|Ошибка|失败|Fehlgeschlagen|Échec
                Cancelled|Отменён|已取消|Abgebrochen|Annulée
                Running|Выполняется|运行中|Läuft|En cours
                Automatic|Автоматически|自动|Automatisch|Automatique
                Reported model maximum|Максимум модели|模型上限|Modellmaximum|Maximum du modèle
                Custom|Вручную|自定义|Benutzerdefiniert|Personnalisé
                Instructions|Инструкции|指令|Anweisungen|Instructions
                Conversation data|Данные диалога|对话数据|Gesprächsdaten|Données de conversation
                Tools and integrations|Инструменты и интеграции|工具和集成|Werkzeuge und Integrationen|Outils et intégrations
                Provider|Провайдер|提供商|Anbieter|Fournisseur
                Apply saves these settings across projects and reconnects the current chat.|Кнопка «Применить» сохраняет настройки для всех проектов и переподключает текущий чат.|点击“应用”保存所有项目的设置并重新连接当前聊天。|„Anwenden“ speichert projektübergreifend und verbindet den aktuellen Chat neu.|Appliquer enregistre pour tous les projets et reconnecte la discussion en cours.
                Apply saves these settings across projects for this provider. Other chats pick them up when opened or reconnected.|Настройки провайдера сохраняются для всех проектов. Другие чаты получат их при открытии или переподключении.|设置适用于所有项目。其他聊天将在打开或重新连接时生效。|Die Anbietereinstellungen gelten projektübergreifend. Andere Chats übernehmen sie beim Öffnen oder Neuverbinden.|Les paramètres du fournisseur valent pour tous les projets. Les autres discussions les appliqueront à l’ouverture ou à la reconnexion.
                Codex builds the OpenAI request. See Requests for the context it actually sent.|Запрос к OpenAI формирует Codex. Отправленный контекст можно посмотреть на вкладке «Запросы».|Codex 构建 OpenAI 请求。实际发送的上下文可在“请求”中查看。|Codex erstellt die OpenAI-Anfrage. Den gesendeten Kontext finden Sie unter „Anfragen“.|Codex prépare la requête OpenAI. Consultez le contexte envoyé dans Requêtes.
                Enabling an Ollama workspace tool also includes project rules and permission context when available.|Включение инструментов проекта в Ollama также добавляет доступные правила проекта и сведения о разрешениях.|启用 Ollama 工作区工具也会附加可用的项目规则和权限信息。|Ollama-Werkzeuge senden auch verfügbare Projektregeln und Berechtigungen.|Les outils du projet ajoutent aussi les règles et autorisations disponibles dans Ollama.
                Your instructions|Ваши инструкции|你的指令|Eigene Anweisungen|Vos instructions
                Optional guidance to send to the model. For example, “Answer in Russian.”|Дополнительные указания модели. Например, «Отвечай на русском».|可选指令，例如“用中文回答”。|Optionale Vorgaben, etwa „Antworte auf Deutsch“.|Consignes facultatives, par exemple « Réponds en français ».
                Context budget|Лимиты контекста|上下文预算|Kontextbudget|Budget de contexte
                Context window|Окно контекста|上下文窗口|Kontextfenster|Fenêtre de contexte
                The window is the model's total budget for input and reply. Use the reported model maximum or enter a limit in tokens.|Общий лимит для ввода и ответа. Выберите максимум модели или укажите число токенов.|输入与回复的总额度。选择模型上限或输入令牌数。|Gesamtbudget für Eingabe und Antwort. Modellmaximum wählen oder Tokenzahl eingeben.|Budget total de la saisie et de la réponse. Choisissez le maximum du modèle ou indiquez un nombre de jetons.
                The window is the model's total budget for input and reply. Automatic uses Codex's model setting.|Общий лимит для ввода и ответа. В автоматическом режиме используется настройка модели в Codex.|输入与回复的总额度。自动模式使用 Codex 模型设置。|Gesamtbudget für Eingabe und Antwort. Automatisch übernimmt den Modellwert von Codex.|Budget total de la saisie et de la réponse. Le mode automatique utilise le réglage de Codex.
                Summarize older messages at|Сжимать историю при|压缩历史的阈值|Verlauf zusammenfassen ab|Résumer l’historique à
                tokens (blank uses Codex default)|токенов (пусто — по умолчанию в Codex)|令牌（留空使用 Codex 默认值）|Token (leer für Codex-Standard)|jetons (vide pour la valeur Codex)
                Summarizing frees room inside the window and can lose details from older messages.|Сжатие освобождает место, но детали старых сообщений могут потеряться.|压缩可腾出空间，但可能丢失旧消息的细节。|Zusammenfassungen sparen Platz, können aber Details verlieren.|Le résumé libère de la place mais peut perdre des détails.
                Input-token warning at|Предупреждать при вводе от|输入警告阈值|Eingabewarnung ab|Alerte de saisie à
                tokens (blank disables warning)|токенов (пусто — без предупреждения)|令牌（留空关闭警告）|Token (leer deaktiviert Warnung)|jetons (vide pour désactiver)
                Adds a notice in Requests when reported input reaches this threshold.|При достижении порога на вкладке «Запросы» появится предупреждение.|达到阈值时在“请求”中显示提示。|Zeigt unter „Anfragen“ einen Hinweis beim Erreichen der Schwelle.|Affiche un avis dans Requêtes lorsque le seuil est atteint.
                Request example|Пример запроса|请求示例|Beispielanfrage|Exemple de requête
                Open latest request JSON|Открыть JSON последнего запроса|打开最近请求的 JSON|JSON der letzten Anfrage öffnen|Ouvrir le JSON de la dernière requête
                Applied settings|Применённые настройки|已应用的设置|Angewandte Einstellungen|Réglages appliqués
                Edited settings|Изменённые настройки|修改后的设置|Geänderte Einstellungen|Réglages modifiés
                Record a chat request in ACP before opening an example.|Включите запись во вкладке ACP и отправьте сообщение, чтобы открыть пример запроса.|在 ACP 中开启记录并发送一条消息，然后打开请求示例。|Aktivieren Sie die Aufzeichnung in ACP und senden Sie eine Nachricht, um ein Beispiel zu öffnen.|Activez la capture dans ACP et envoyez un message pour ouvrir un exemple.
                Recording unavailable. Open the latest request JSON again.|Запись недоступна. Откройте JSON последнего запроса ещё раз.|记录不可用。请重新打开最近请求的 JSON。|Aufzeichnung nicht verfügbar. Öffnen Sie erneut das JSON der letzten Anfrage.|Enregistrement indisponible. Rouvrez le JSON de la dernière requête.
                No changes in this recording.|В этой записи нет изменений.|这条记录没有变化。|Keine Änderungen in dieser Aufzeichnung.|Aucune modification dans cet enregistrement.
                Open a chat with this provider to inspect its requests.|Откройте чат с этим провайдером для просмотра запросов.|打开此提供商的聊天以查看请求。|Chat mit diesem Anbieter öffnen, um Anfragen zu sehen.|Ouvrez une discussion avec ce fournisseur pour voir ses requêtes.
                Could not read the recorded request. Check the connection and retry.|Не удалось прочитать запись. Проверьте подключение и повторите попытку.|无法读取记录。请检查连接并重试。|Aufzeichnung nicht lesbar. Verbindung prüfen und erneut versuchen.|Lecture impossible. Vérifiez la connexion et réessayez.
                Reading recording…|Чтение записи…|正在读取记录…|Aufzeichnung wird gelesen…|Lecture en cours…
                Enter a custom context window.|Укажите размер окна контекста.|请输入上下文窗口大小。|Kontextgröße eingeben.|Indiquez la taille du contexte.
                Compaction must start before the context window fills.|Порог сжатия должен быть меньше размера окна.|压缩阈值必须小于窗口大小。|Schwelle muss kleiner als das Fenster sein.|Le seuil doit être inférieur à la fenêtre.
                Wait for the current turn to finish.|Дождитесь завершения текущего ответа.|请等待当前回复完成。|Aktuelle Antwort abwarten.|Attendez la fin de la réponse.
                The chat could not reconnect.|Не удалось переподключить чат.|聊天重新连接失败。|Neuverbindung fehlgeschlagen.|Reconnexion impossible.
                External tools (MCP)|Внешние инструменты (MCP)|外部工具 (MCP)|Externe Werkzeuge (MCP)|Outils externes (MCP)
                MCP connects the assistant to tools supplied by other programs. A server is a connection that provides one or more tools.|MCP подключает инструменты других программ. Каждый сервер предоставляет один или несколько инструментов.|MCP 连接其他程序提供的工具。每个服务器提供一个或多个工具。|MCP verbindet Tools anderer Programme. Jeder Server bietet ein oder mehrere Tools.|MCP relie les outils d’autres programmes. Chaque serveur fournit un ou plusieurs outils.
                Enter a server name such as docs to allow its tools, or docs/search to allow only search. Separate multiple entries with commas. Leave blank to send no MCP tools.|Укажите docs для всего сервера или docs/search только для поиска. Разделяйте записи запятыми. Пустое поле отключает инструменты MCP.|输入 docs 允许整个服务器，或 docs/search 仅允许搜索。用逗号分隔，留空禁用 MCP 工具。|docs erlaubt den Server, docs/search nur die Suche. Mit Kommas trennen. Leer deaktiviert MCP-Tools.|docs autorise le serveur, docs/search seulement la recherche. Séparez par des virgules. Laissez vide pour désactiver MCP.
                Allowed servers or tools|Разрешённые серверы или инструменты|允许的服务器或工具|Erlaubte Server oder Tools|Serveurs ou outils autorisés
                Add|Добавить|添加|Hinzufügen|Ajouter
                List Configured MCP|Показать настройки MCP|列出已配置的 MCP|MCP-Verbindungen anzeigen|Lister les connexions MCP
                Open a chat to list connections from its Codex configuration.|Откройте чат для просмотра подключений Codex.|打开聊天以查看 Codex 连接。|Chat für Codex-Verbindungen öffnen.|Ouvrez une discussion pour voir les connexions Codex.
                Lists configured connections and explicitly allowed tool names.|Показывает подключения и явно разрешённые инструменты.|列出连接和明确允许的工具。|Zeigt Verbindungen und ausdrücklich erlaubte Tools.|Affiche les connexions et les outils explicitement autorisés.
                MCP settings are unavailable.|Настройки MCP недоступны.|MCP 设置不可用。|MCP-Einstellungen nicht verfügbar.|Paramètres MCP indisponibles.
                No configured MCP servers were reported.|Нет настроенных серверов MCP.|没有配置 MCP 服务器。|Keine MCP-Server konfiguriert.|Aucun serveur MCP configuré.
                Bundled Codex instructions|Встроенные инструкции Codex|内置 Codex 指令|Codex-Standardanweisungen|Instructions intégrées de Codex
                Writing style from bundled instructions|Стиль ответов из встроенных инструкций|内置写作风格|Vorgegebener Schreibstil|Style de rédaction intégré
                Unclassified system and developer messages|Прочие системные сообщения и инструкции разработчика|未分类的系统和开发者消息|Sonstige System- und Entwicklernachrichten|Autres messages système et développeur
                Project rules (AGENTS.md)|Правила проекта (AGENTS.md)|项目规则 (AGENTS.md)|Projektregeln (AGENTS.md)|Règles du projet (AGENTS.md)
                Edit code with apply_patch|Править код с apply_patch|使用 apply_patch 编辑代码|Code mit apply_patch bearbeiten|Modifier le code avec apply_patch
                Mode|Режим|模式|Modus|Mode
                Read-only|Только чтение|只读|Schreibgeschützt|Lecture seule
                Workspace access|Доступ к проекту|工作区访问|Arbeitsbereich|Accès au projet
                Auto review|Автопроверка|自动审核|Automatische Prüfung|Vérification auto
                Full access|Полный доступ|完全访问|Vollzugriff|Accès complet
                Confirm shell commands|Подтверждать shell|确认终端命令|Shell bestätigen|Confirmer le shell
                Confirm web searches|Подтверждать веб-поиск|确认网络搜索|Websuche bestätigen|Confirmer la recherche web
                Use apply_patch to edit text files. Make one apply_patch call per file.|Правь текстовые файлы через apply_patch. Делай один вызов apply_patch на файл.|使用 apply_patch 编辑文本文件。每个文件单独调用一次 apply_patch。|Textdateien mit apply_patch bearbeiten. apply_patch pro Datei einmal aufrufen.|Modifier les fichiers texte avec apply_patch. Faire un appel apply_patch par fichier.
                Ask the user for confirmation before running any shell command.|Перед выполнением любой shell-команды запрашивай подтверждение у пользователя.|执行任何终端命令前，先请用户确认。|Vor jedem Shell-Befehl die Bestätigung des Nutzers einholen.|Demander la confirmation de l’utilisateur avant d’exécuter toute commande shell.
                Show the exact command and its working directory. Ask before running it, including commands that only read files.|Показывать команду и её рабочую папку. Запрашивать подтверждение перед запуском, в том числе для чтения.|显示完整命令及其工作目录。即使命令只读取文件，也需先请求批准。|Den genauen Befehl und sein Arbeitsverzeichnis anzeigen. Auch für reine Lesezugriffe vorher nachfragen.|Afficher la commande exacte et son répertoire de travail. Demander l’accord avant de l’exécuter, même pour une simple lecture.
                Show the planned search query in chat and wait for approval before searching.|Показывать поисковый запрос в чате и ждать подтверждения перед поиском.|在聊天中显示搜索词，等待批准后再搜索。|Die geplante Suchanfrage im Chat anzeigen und vor der Suche auf Zustimmung warten.|Afficher la requête envisagée dans la discussion et attendre l’accord avant de lancer la recherche.
                These rules are sent to the assistant. The chat mode controls tool permissions.|Эти правила передаются ассистенту. Права инструментов задаются режимом чата.|这些规则会发送给助手。工具权限由聊天模式控制。|Diese Regeln werden an den Assistenten gesendet. Der Chatmodus steuert die Tool-Berechtigungen.|Ces règles sont transmises à l’assistant. Le mode de la discussion contrôle les autorisations des outils.
                These rules are sent to the assistant. Read-only approval rules include permission context.|Эти правила передаются ассистенту. Вместе с правилами подтверждения для режима «Только чтение» передаётся контекст разрешений.|这些规则会发送给助手。只读审批规则会附带权限上下文。|Diese Regeln werden an den Assistenten gesendet. Regeln zur Bestätigung im schreibgeschützten Modus enthalten den Berechtigungskontext.|Ces règles sont transmises à l’assistant. Les règles d’approbation en lecture seule incluent le contexte des autorisations.
                Environment and permissions|Окружение и разрешения|环境和权限|Umgebung und Berechtigungen|Environnement et autorisations
                Skill catalog|Каталог навыков|技能目录|Skill-Katalog|Catalogue de compétences
                Collaboration and subagents|Совместная работа и субагенты|协作和子代理|Zusammenarbeit und Unteragenten|Collaboration et sous-agents
                Earlier conversation messages|Предыдущие сообщения|之前的消息|Frühere Nachrichten|Messages précédents
                Compacted conversation summaries|Сводки сжатой истории|压缩对话摘要|Gesprächszusammenfassungen|Résumés de conversation
                Earlier tool calls and results|Предыдущие вызовы инструментов и результаты|之前的工具调用和结果|Frühere Toolaufrufe und Ergebnisse|Appels et résultats antérieurs des outils
                Attachments|Вложения|附件|Anhänge|Pièces jointes
                Shell commands|Команды оболочки|终端命令|Shell-Befehle|Commandes shell
                File edits with apply_patch|Правка файлов через apply_patch|使用 apply_patch 编辑文件|Dateiänderungen mit apply_patch|Modification avec apply_patch
                Read workspace images|Просмотр изображений проекта|读取工作区图片|Projektbilder lesen|Lire les images du projet
                Plugins, Apps and web search|Плагины, приложения и веб-поиск|插件、应用和网络搜索|Plugins, Apps und Websuche|Extensions, applications et recherche web
                Plugins and Apps|Плагины и приложения|插件和应用|Plugins und Apps|Extensions et applications
                Web search|Веб-поиск|网络搜索|Websuche|Recherche web
                Allows connected apps, plugins and their tool descriptions.|Разрешает подключённые приложения, плагины и описания их инструментов.|允许已连接的应用、插件及其工具描述。|Erlaubt verbundene Apps, Plugins und ihre Werkzeugbeschreibungen.|Autorise les applications et extensions connectées ainsi que les descriptions de leurs outils.
                Allows the built-in web search tool when available.|Разрешает встроенный веб-поиск, если он доступен.|允许使用内置网络搜索工具（如可用）。|Erlaubt die integrierte Websuche, sofern verfügbar.|Autorise la recherche web intégrée lorsqu’elle est disponible.
                Let the assistant request a capability|Разрешить ассистенту запрашивать доступ|允许助手申请权限|Assistent darf Zugriff anfordern|Autoriser l’assistant à demander un accès
                Codex supplies a long general prompt explaining how to approach coding tasks, inspect a project and report results. Turn this on for coding guidance. Turning it off removes the bundled prompt while keeping your own instructions.|Добавляет общие рекомендации по коду, изучению проекта и отчётам. Ваши инструкции сохраняются и при отключении.|添加编程、检查项目和汇报结果的指导。关闭后仍保留你的指令。|Ergänzt Hinweise zu Code, Projektprüfung und Berichten. Eigene Anweisungen bleiben erhalten.|Ajoute des conseils de programmation, d’analyse et de compte rendu. Vos consignes restent actives.
                With bundled instructions enabled, keep the sections on tone, progress updates and final answers. Turn this off if you prefer to describe your own response style in Your instructions.|Задаёт тон и формат отчётов и ответов. Отключите для собственного стиля.|控制语气、进度更新和最终回答。关闭后可自定义风格。|Legt Ton und Berichte fest. Für eigenen Stil ausschalten.|Définit le ton et la forme des réponses. Désactivez pour utiliser votre style.
                Codex can add hidden messages with the role developer or system. This switch sends text left over after the plugin recognizes project rules, permissions, skills and other named sections. It can include extra guidance from the client or new message formats the plugin has yet to recognize. Leave it off unless you need that guidance. Look for other under inputPartBytes in the preview and inspect the developer messages below it.|Передаёт нераспознанные служебные инструкции. Проверьте раздел other в предпросмотре.|发送未识别的内部指令。请检查预览中的 other。|Sendet nicht erkannte interne Anweisungen. In der Vorschau unter other prüfen.|Envoie les consignes internes non reconnues. Vérifiez other dans l’aperçu.
                Codex collects rules from AGENTS.md files, for example which commands require approval or how to format code. The model sees their contents and can follow them. Enabling workspace tools also requests these rules, even with this box cleared.|Передаёт модели правила из AGENTS.md, включая требования к командам и форматированию.|发送 AGENTS.md 中的命令和格式规则。|Sendet Regeln aus AGENTS.md für Befehle und Formatierung.|Transmet les règles de commande et de formatage de AGENTS.md.
                Shares the working folder, operating environment, sandbox rules and instructions for requesting approval. These can reveal local paths. Workspace tools include this information automatically. Actual permissions remain controlled by the chat mode.|Передаёт рабочий каталог, ограничения и правила согласования. Может раскрыть локальные пути. Инструменты проекта добавляют эти сведения автоматически.|发送工作目录、沙箱和审批规则，可能暴露本地路径。工作区工具自动附加此信息。|Sendet Arbeitsordner und Freigaberegeln, auch lokale Pfade. Projekttools ergänzen diese automatisch.|Transmet dossier et autorisations, y compris les chemins locaux. Les outils du projet les ajoutent automatiquement.
                Shares the names and locations of available workflows, such as document editing, so the model can decide when to read their instructions. A long catalog adds text even on a greeting. Leave this off for ordinary conversation.|Передаёт названия и пути к инструкциям навыков. Большой список увеличивает запрос.|发送技能名称和路径。长目录会增加请求大小。|Sendet Namen und Pfade der Skills. Lange Listen vergrößern die Anfrage.|Transmet noms et chemins des compétences. Les longues listes augmentent la requête.
                Includes directions about planning together and assigning work to other agents. Enable this when using collaboration features. The ability to start agents also depends on the tools available in this chat.|Добавляет инструкции по планированию и делегированию. Запуск агентов зависит от доступных инструментов.|添加规划和委派说明。启动代理需要相应工具。|Ergänzt Planung und Delegation. Agenten benötigen passende Tools.|Ajoute les consignes de planification et délégation. Les agents nécessitent les outils adaptés.
                Resends earlier user messages and assistant replies so references like ‘fix the second one’ make sense. Clear this to focus on the latest question. Previous tool output and compressed history have their own switches below.|Повторно отправляет прошлые сообщения и ответы. Сводки и результаты инструментов включаются отдельно.|重新发送历史消息和回复。摘要与工具结果单独设置。|Sendet frühere Nachrichten erneut. Zusammenfassungen und Tools separat einstellen.|Renvoie les messages précédents. Résumés et résultats se règlent séparément.
                After Codex shortens a long chat, a summary may be the only remaining record of early decisions. Include it to retain that context. It may mention files and tool results. Requires earlier conversation messages.|Сохраняет контекст после сжатия, включая упоминания файлов и результатов. Требует включённой истории.|压缩后保留上下文，可能包含文件和结果。需要启用历史消息。|Bewahrt Kontext nach Komprimierung, auch Dateihinweise. Erfordert Verlauf.|Conserve le contexte après compression, y compris les fichiers cités. Nécessite l’historique.
                Resends previous commands, their arguments and output, which may contain source code or long logs. Enable this when the next question depends on earlier results. Tools can still return their results during the current turn.|Повторно отправляет команды, аргументы и вывод, включая код и длинные журналы.|重新发送命令、参数和输出，可能包含源码和长日志。|Sendet Befehle, Argumente und Ausgaben einschließlich Code und Protokollen erneut.|Renvoie commandes, arguments et sorties, y compris code et journaux.
                Allows you to send files and screenshots with a message. When disabled, the plugin asks you to remove attachments before sending. Reading images directly from disk is a separate tool.|Разрешает отправлять файлы и снимки экрана. Чтение с диска настраивается отдельно.|允许发送文件和截图。读取本地图片需单独设置。|Erlaubt Dateien und Screenshots. Bilder von der Festplatte separat aktivieren.|Permet l’envoi de fichiers et captures. La lecture sur disque se règle séparément.
                Offers command execution tools so the model can search files, read code and run programs. Their descriptions take space before the first command runs. The chat permission mode controls which commands require approval.|Позволяет искать файлы, читать код и запускать программы в пределах разрешений чата.|根据聊天权限搜索文件、读取代码和运行程序。|Erlaubt Dateisuche, Lesen und Ausführen gemäß Chatberechtigungen.|Permet de chercher, lire et exécuter selon les autorisations de la discussion.
                Offers the apply_patch tool so the assistant can propose changes as a diff in the IDE. Enable this for editing tasks. Shell commands may also modify files when permitted by the chat mode.|Позволяет предлагать правки в IDE. Команды оболочки тоже могут менять файлы, если это разрешено.|允许在 IDE 中提出修改。有权限时终端命令也能修改文件。|Erlaubt Änderungsvorschläge in der IDE. Auch Shell-Befehle können mit Berechtigung schreiben.|Permet de proposer des modifications dans l’IDE. Le shell peut aussi écrire si autorisé.
                Offers view_image so the assistant can inspect an image by path inside the workspace. Use this for screenshots or design files already on disk. Sending a screenshot yourself uses Attachments.|Инструмент view_image открывает изображения по пути в проекте. Для отправки снимка используйте вложения.|view_image 按路径读取项目图片。发送截图请用附件。|view_image liest Projektbilder über den Pfad. Screenshots als Anhang senden.|view_image lit une image par son chemin. Envoyez les captures en pièce jointe.
                Allows integrations and their tool descriptions, including connected apps and web search where available. In Ollama this also passes through tools outside the named workspace and MCP groups. Large tool catalogs can add substantial input even when no tools run.|Передаёт описания интеграций. Для Ollama включает также инструменты вне групп проекта и MCP.|提供集成说明。Ollama 还会包含工作区和 MCP 以外的工具。|Sendet Integrationen. Bei Ollama auch Tools außerhalb von Projekt und MCP.|Transmet les intégrations. Avec Ollama, inclut aussi les outils hors projet et MCP.
                Adds a short request to the model on every regular turn. If it needs a disabled capability it can ask for access. Use the review button in the chat to grant access for one turn or decline. Clear this box to omit that request.|Добавляет к сообщениям указание запрашивать недостающий доступ. В чате можно разрешить его на один ход или отказать.|提示助手申请缺少的权限。可在聊天中允许一轮或拒绝。|Fordert den Assistenten auf, fehlenden Zugriff anzufragen. Für eine Runde erlauben oder ablehnen.|Invite l’assistant à demander les accès manquants. Acceptez pour un tour ou refusez.
                Started|Начат|已开始|Gestartet|Démarrée
                Chat title|Заголовок чата|聊天标题|Chattitel|Titre de discussion
                Next-message suggestion|Подсказка следующего сообщения|下一条消息建议|Nachrichtenvorschlag|Suggestion de message
                Context compaction|Сжатие контекста|压缩上下文|Kontextkomprimierung|Compression du contexte
                Use an MCP server name or server/tool.|Укажите сервер MCP или сервер/инструмент.|请输入 MCP 服务器名或服务器/工具。|MCP-Server oder Server/Tool eingeben.|Indiquez un serveur MCP ou serveur/outil.
                Compaction threshold|Порог сжатия|压缩阈值|Komprimierungsschwelle|Seuil de compression
                Input-token warning|Порог предупреждения|输入警告阈值|Warnschwelle|Seuil d’alerte
                Enter a positive token count for %s.|Укажите положительное число токенов для «%s».|请为“%s”输入正整数。|Positive Tokenzahl für „%s“ eingeben.|Saisissez un nombre positif de jetons pour « %s ».
                Saved across projects for %s.|Настройки %s сохранены для всех проектов.|已为所有项目保存 %s 设置。|Für %s projektübergreifend gespeichert.|Réglages de %s enregistrés pour tous les projets.
                tokens|токенов|令牌|Token|jetons
                bytes|байт|字节|Byte|octets
                %d characters, select Raw formatting for full text|%d символов, полный текст в исходном формате|%d 个字符，选择原始格式查看全文|%d Zeichen, vollständiger Text im Originalformat|%d caractères, texte complet au format brut
                Reported input reached the configured threshold of %s tokens.|Достигнут заданный порог ввода в %s токенов.|输入已达到 %s 个令牌的阈值。|Eingabeschwelle von %s Token erreicht.|Seuil de %s jetons d’entrée atteint.
                """.lines().toList()) {
            var values = line.split("\\|");
            TEXT.put(values[0], values);
        }
    }

    static String tr(String source) {
        var values = TEXT.get(source);
        return values == null ? source : values[language];
    }

    static void message(JComponent component, String source) {
        dynamic(component, () -> tr(source));
    }

    static void dynamic(JComponent component, java.util.function.Supplier<String> text) {
        Runnable update = () -> render(component, text.get());
        component.putClientProperty("codexAcp.message", update);
        update.run();
    }

    private static void render(JComponent component, String source) {
        if (component instanceof JLabel label) label.setText(source);
        else if (component instanceof JTextArea area) {
            area.setText(source);
            area.setCaretPosition(0);
        }
    }

    JComboBox<String> selector(Runnable refresh) {
        var selector = new JComboBox<>(LANGUAGES);
        selector.setSelectedIndex(language);
        selector.addActionListener(event -> {
            language = selector.getSelectedIndex();
            PropertiesComponent.getInstance().setValue(KEY, LANGUAGES[language].substring(0, 2));
            updates.forEach(Runnable::run);
            refresh.run();
        });
        return selector;
    }

    // Bind only fixed captions, never input fields, JSON viewers or combo box data.
    void bind(Component component) {
        if (!(component instanceof JComponent ui)) return;
        add(() -> {
            if (ui.getClientProperty("codexAcp.message") instanceof Runnable update) update.run();
        });
        String tooltip = AcpTooltip.text(ui);
        if (tooltip != null && tooltip.lines().anyMatch(TEXT::containsKey)) {
            add(() -> AcpTooltip.set(ui, tooltip.lines().map(AcpSettingsLanguage::tr).collect(Collectors.joining("\n"))));
        }
        if (ui.getBorder() instanceof TitledBorder border) {
            String title = border.getTitle();
            add(() -> border.setTitle(tr(title)));
        }
        if (ui instanceof AbstractButton button) {
            String text = button.getText();
            if (TEXT.containsKey(text)) add(() -> button.setText(tr(text)));
        } else if (ui instanceof JLabel label) {
            String text = label.getText();
            if (ui.getClientProperty("codexAcp.message") == null && TEXT.containsKey(text)) add(() -> label.setText(tr(text)));
        } else if (ui instanceof JTextArea area && !area.isEditable() && !area.isFocusable()) {
            String text = area.getText();
            add(() -> area.setText(tr(text)));
        } else if (!(ui instanceof JComboBox<?> || ui instanceof javax.swing.text.JTextComponent)) {
            for (var child : ui.getComponents()) bind(child);
        }
    }

    private void add(Runnable update) {
        updates.add(update);
        update.run();
    }
}
