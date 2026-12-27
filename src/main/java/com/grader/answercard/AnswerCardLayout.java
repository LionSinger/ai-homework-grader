package com.grader.answercard;

import lombok.Getter;

/**
 * 答题卡版面布局：涂卡区（含二值图）与选择题区/填空题区裁切块。
 */
@Getter
public class AnswerCardLayout {

    private final AnswerCardImage card;
    private final AnswerCardCrop choice;
    private final AnswerCardCrop blank;
    private final Double choiceScore;
    private final Double blankScore;

    public AnswerCardLayout(AnswerCardImage card, AnswerCardCrop choice, AnswerCardCrop blank,
                            Double choiceScore, Double blankScore) {
        this.card = card;
        this.choice = choice != null && choice.isValid() ? choice : null;
        this.blank = blank != null && blank.isValid() ? blank : null;
        this.choiceScore = choiceScore;
        this.blankScore = blankScore;
    }

    public boolean hasCard() {
        return card != null;
    }

    public boolean hasCrop() {
        return choice != null || blank != null;
    }

    public boolean isEmpty() {
        return card == null && choice == null && blank == null;
    }
}
