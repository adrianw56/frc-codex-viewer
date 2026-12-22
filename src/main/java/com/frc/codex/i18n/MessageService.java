package com.frc.codex.i18n;

import java.util.List;

import com.frc.codex.model.i18n.Translations;

public interface MessageService {

    Translations getTranslations();

    List<String> getSupportedLanguages();

    byte[] getLanguageJsonBytes(String language);

    String getLanguageEtag(String language);
}
