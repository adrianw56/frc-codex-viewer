package com.frc.codex.controllers;

import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ModelAttribute;
import com.frc.codex.i18n.MessageService;
import com.frc.codex.properties.FilingIndexProperties;

@ControllerAdvice
public class GlobalControllerAdvice {
    private final MessageService messageService;
    private final FilingIndexProperties properties;

    public GlobalControllerAdvice(MessageService messageService, FilingIndexProperties properties) {
        this.messageService = messageService;
        this.properties = properties;
    }

    @ModelAttribute
    public void addTranslations(Model model) {
        model.addAttribute("supportedLanguages", messageService.getSupportedLanguages());
        model.addAttribute("privacyNoticeUrl", properties.privacyNoticeUrl());
        model.addAttribute("showBetaBanner", properties.showBetaBanner());
    }
}
