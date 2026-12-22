package com.frc.codex.controllers;

import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ModelAttribute;
import com.frc.codex.i18n.MessageService;

@ControllerAdvice
public class GlobalControllerAdvice {
    private final MessageService messageService;

    public GlobalControllerAdvice(MessageService messageService) {
        this.messageService = messageService;
    }

    @ModelAttribute
    public void addTranslations(Model model) {
        model.addAttribute("supportedLanguages", messageService.getSupportedLanguages());
    }
}
