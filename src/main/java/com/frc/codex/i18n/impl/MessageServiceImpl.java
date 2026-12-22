package com.frc.codex.i18n.impl;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import com.frc.codex.i18n.MessageService;
import com.frc.codex.model.i18n.Translations;
import com.frc.codex.model.i18n.TranslationsEntry;

@Component
public class MessageServiceImpl implements MessageService {
    private static final String I18N_PATH = "classpath:i18n/*/*.json";
    private static final String DEFAULT_LANG = "en";
    private final Translations translations;
    private final List<String> supportedLanguages;
    private final Map<String, byte[]> serializedByLang;
    private final Map<String, String> etagByLang;

    public MessageServiceImpl() {
        ObjectMapper objectMapper = new ObjectMapper();
        this.translations = loadTranslations(objectMapper);

        List<String> langs = new ArrayList<>(translations.getMessages().keySet());
        langs.sort((a, b) -> {
            if (DEFAULT_LANG.equals(a)) return -1;
            if (DEFAULT_LANG.equals(b)) return 1;
            return a.compareTo(b);
        });
        this.supportedLanguages = List.copyOf(langs);

        Map<String, byte[]> jsonMap = new HashMap<>();
        Map<String, String> etagMap = new HashMap<>();
        for (Map.Entry<String, Map<String, Map<String, Object>>> entry : translations.getMessages().entrySet()) {
            byte[] bytes = objectMapper.writeValueAsBytes(entry.getValue());
            jsonMap.put(entry.getKey(), bytes);
            etagMap.put(entry.getKey(), computeEtag(bytes));
        }
        this.serializedByLang = Collections.unmodifiableMap(jsonMap);
        this.etagByLang = Collections.unmodifiableMap(etagMap);
    }

    private Translations loadTranslations(ObjectMapper objectMapper) {
        PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
        Translations.Builder translationsBuilder = Translations.builder();

        try {
            Resource[] resources = resolver.getResources(I18N_PATH);

            for (Resource resource : resources) {
                String path = resource.getURI().toString();

                String[] parts = path.split("/i18n/")[1].split("/");
                String language = parts[0];
                String namespace = parts[1].replace(".json", "");

                try (InputStream inputStream = resource.getInputStream()) {
                    Map<String, Object> translations = objectMapper.readValue(inputStream, new TypeReference<>() {});
                    TranslationsEntry translationsEntry = new TranslationsEntry(language, namespace, translations);
                    translationsBuilder.addEntry(translationsEntry);
                }
            }
        } catch (IOException e) {
            throw new RuntimeException("Failed to load translation files", e);
        }
        return translationsBuilder.build();
    }

    private static String computeEtag(byte[] content) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(content);
            return "\"" + HexFormat.of().formatHex(digest, 0, 8) + "\"";
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    @Override
    public Translations getTranslations() {
        return translations;
    }

    @Override
    public List<String> getSupportedLanguages() {
        return supportedLanguages;
    }

    @Override
    public byte[] getLanguageJsonBytes(String language) {
        return serializedByLang.get(language);
    }

    @Override
    public String getLanguageEtag(String language) {
        return etagByLang.get(language);
    }
}
