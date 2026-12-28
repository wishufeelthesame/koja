package koja.ui;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javafx.event.EventDispatcher;
import javafx.scene.Node;
import javafx.scene.control.ComboBox;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.TableCell;
import javafx.scene.control.TableRow;
import javafx.scene.control.TextField;
import javafx.scene.control.skin.ComboBoxListViewSkin;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.util.StringConverter;
import koja.core.Project.Flag;
import koja.core.Project.Row;
import koja.core.Project.RowKind;
import koja.core.Project.Speaker;
import koja.core.Project.VideoType;
import koja.core.TranslationValidator;

/** 검수 표의 셀 편집기와 시각 강조·라벨 도우미. */
final class ReviewCells {
    static final String UNASSIGNED_SPEAKER = "";

    private ReviewCells() {}

    static void applyRowStyle(TableRow<Row> row, Row item, boolean empty) {
        if (empty || item == null) {
            row.setStyle("");
            return;
        }
        if (row.isSelected()) {
            // 선택 행은 기본 선택 배경을 유지해 글자 가독성을 지키고 왼쪽 테두리로만 구분한다.
            String border = accentColor(item);
            row.setStyle(border == null ? "" : "-fx-border-color: transparent transparent transparent " + border
                    + "; -fx-border-width: 0 0 0 4;");
            return;
        }
        if (item.kind() == RowKind.QUESTION_JA) {
            row.setStyle("-fx-background-color: #FFF3B0;");
        } else if (item.kind() == RowKind.QUESTION_KO) {
            row.setStyle("-fx-background-color: #FFF9C4;");
        } else if (item.flags().contains(Flag.TEXT_UNSURE)) {
            row.setStyle("-fx-background-color: #FFEBEE;");
        } else if (item.flags().contains(Flag.SPEAKER_UNSURE)) {
            row.setStyle("-fx-background-color: #FFF3E0;");
        } else {
            row.setStyle("");
        }
    }

    private static String accentColor(Row item) {
        if (item.flags().contains(Flag.TEXT_UNSURE)) {
            return "#E53935";
        }
        if (item.flags().contains(Flag.SPEAKER_UNSURE)) {
            return "#FB8C00";
        }
        if (item.kind() == RowKind.QUESTION_JA || item.kind() == RowKind.QUESTION_KO) {
            return "#F9A825";
        }
        return null;
    }

    static String rowKindLabel(RowKind kind) {
        if (kind == null) {
            return "";
        }
        return switch (kind) {
            case LINE -> "대사";
            case QUESTION_KO -> "질문(한)";
            case QUESTION_JA -> "질문(일)";
        };
    }

    static String videoTypeLabel(VideoType type) {
        if (type == null) {
            return "자동 판별";
        }
        return switch (type) {
            case INTERVIEW_JA -> "인터뷰 (일본어 질문)";
            case INTERVIEW_KO -> "인터뷰 (한국어 질문)";
            case FREE -> "자유 발언";
            case MIXED -> "혼합";
        };
    }

    /** 플래그 열 글자. 빈 번역은 저장하는 플래그가 아니라 행에서 계산한다(D-094). */
    static String formatFlags(Row row) {
        Stream<String> flags = row.flags().stream().map(f -> switch (f) {
            case SPEAKER_UNSURE -> "화자 확인";
            case TEXT_UNSURE -> "내용 확인";
        });
        Stream<String> emptyJa = TranslationValidator.needsTranslation(row) ? Stream.of("번역 확인") : Stream.empty();
        return Stream.concat(flags, emptyJa).collect(Collectors.joining(", "));
    }

    /** 행 배경은 질문 행의 노란색과 겹치고 선택하면 사라져서 일본어 칸만 칠한다(D-094). */
    static String jaCellStyle(Row row) {
        return row != null && TranslationValidator.needsTranslation(row) ? "-fx-background-color: #FFCDD2;" : "";
    }

    /**
     * 목록이 닫힐 때 한 번만 고른 값을 넘긴다. 고르지 않고 닫았으면 null이다. JavaFX는 방향키로 목록을 지나가기만 해도 콤보 값을 바꾸므로
     * 값 변경으로는 확정할 수 없다. Enter·Space와 항목 클릭(누른 항목 위에서 떼기)만 확정이고, Esc와 목록 바깥 클릭은 취소다(D-115).
     */
    private static <T> void onListClosed(ComboBox<T> box, Consumer<T> finish) {
        int[] picked = { -1 };
        int[] pressed = { -1 };
        box.skinProperty().addListener((obs, old, skin) -> {
            if (skin instanceof ComboBoxListViewSkin<?> listSkin) {
                ListView<?> list = (ListView<?>) listSkin.getPopupContent();
                list.addEventFilter(KeyEvent.KEY_PRESSED, e -> picked[0] =
                        e.getCode() == KeyCode.ENTER || e.getCode() == KeyCode.SPACE ? list.getFocusModel().getFocusedIndex() : -1);
                list.addEventFilter(MouseEvent.MOUSE_PRESSED,
                        e -> pressed[0] = e.getButton() == MouseButton.PRIMARY ? itemIndex(list, e) : -1);
                list.addEventFilter(MouseEvent.MOUSE_DRAGGED, e -> {
                    // 손가락으로 밀면 JavaFX도 고르지 않는다.
                    if (e.isSynthesized()) {
                        pressed[0] = -1;
                    }
                });
                // 스킨이 먼저 등록한 필터가 떼는 순간 목록을 닫는다. 그보다 앞서 정해야 해서 필터가 아니라 디스패처에서 본다.
                // 터치는 목록이 닫힌 뒤에야 콤보 값이 바뀌므로 콤보 값이 아니라 항목 번호를 기억한다.
                EventDispatcher dispatcher = list.getEventDispatcher();
                list.setEventDispatcher((e, tail) -> {
                    if (e instanceof MouseEvent m && m.getEventType() == MouseEvent.MOUSE_RELEASED) {
                        picked[0] = itemIndex(list, m) == pressed[0] ? pressed[0] : -1;
                    }
                    return dispatcher.dispatchEvent(e, tail);
                });
            }
        });
        box.setOnShowing(e -> picked[0] = pressed[0] = -1);
        box.setOnHidden(e -> finish.accept(picked[0] < 0 ? null : box.getItems().get(picked[0])));
    }

    /** 마우스가 놓인 목록 항목의 번호. 스크롤 막대, 빈 줄, 목록 밖이면 -1. 누른 채 끌면 이벤트가 누른 항목으로 계속 오므로 좌표도 본다. */
    private static int itemIndex(ListView<?> list, MouseEvent e) {
        return Stream.iterate((Node) e.getTarget(), Objects::nonNull, Node::getParent)
                .filter(n -> n instanceof ListCell<?> c && !c.isEmpty() && isOver(c, e) && isOver(list, e))
                .mapToInt(n -> ((ListCell<?>) n).getIndex()).findFirst().orElse(-1);
    }

    private static boolean isOver(Node node, MouseEvent e) {
        return node.contains(node.sceneToLocal(e.getSceneX(), e.getSceneY()));
    }

    /** 행 종류를 드롭다운으로 변경하는 셀. */
    static final class KindCell extends TableCell<Row, RowKind> {
        private final ComboBox<RowKind> box = new ComboBox<>();

        KindCell(BiConsumer<Integer, RowKind> onCommit) {
            box.getItems().addAll(RowKind.values());
            box.setConverter(new StringConverter<>() {
                @Override
                public String toString(RowKind k) {
                    return rowKindLabel(k);
                }

                @Override
                public RowKind fromString(String s) {
                    return null;
                }
            });
            onListClosed(box, chosen -> {
                if (!isEditing() || chosen == null || chosen == getItem()) {
                    cancelEdit();
                    return;
                }
                int idx = getIndex();
                commitEdit(chosen);
                onCommit.accept(idx, chosen);
            });
        }

        @Override
        public void startEdit() {
            if (isEmpty()) {
                return;
            }
            super.startEdit();
            if (isEditing()) {
                box.setValue(getItem());
                setText(null);
                setGraphic(box);
                box.requestFocus();
                box.show();
            }
        }

        @Override
        public void cancelEdit() {
            super.cancelEdit();
            setGraphic(null);
            setText(rowKindLabel(getItem()));
        }

        @Override
        protected void updateItem(RowKind item, boolean empty) {
            super.updateItem(item, empty);
            if (empty || item == null) {
                setGraphic(null);
                setText(null);
            } else if (isEditing()) {
                setGraphic(box);
                setText(null);
            } else {
                setGraphic(null);
                setText(rowKindLabel(item));
            }
        }
    }

    /** 화자를 드롭다운으로 변경하는 셀. QUESTION_JA 행은 비워 두고 편집을 막는다. */
    static final class SpeakerCell extends TableCell<Row, String> {
        private final ComboBox<String> box = new ComboBox<>();
        private final Supplier<List<Speaker>> speakersSupplier;
        private final Supplier<Map<String, String>> namesSupplier;

        SpeakerCell(
                Supplier<List<Speaker>> speakersSupplier,
                Supplier<Map<String, String>> namesSupplier,
                BiConsumer<Integer, String> onCommit) {
            this.speakersSupplier = speakersSupplier;
            this.namesSupplier = namesSupplier;
            box.setConverter(new StringConverter<>() {
                @Override
                public String toString(String id) {
                    return id == null || id.isEmpty() ? "(미배정)" : namesSupplier.get().getOrDefault(id, id);
                }

                @Override
                public String fromString(String s) {
                    return null;
                }
            });
            onListClosed(box, chosen -> {
                // 같은 화자를 다시 골라도 넘기면 화자 확인 플래그가 바뀐다(D-096).
                if (!isEditing() || chosen == null || chosen.equals(getItem())) {
                    cancelEdit();
                    return;
                }
                int idx = getIndex();
                commitEdit(chosen);
                onCommit.accept(idx, chosen.isEmpty() ? null : chosen);
            });
        }

        @Override
        public void startEdit() {
            Row row = getTableRow() == null ? null : getTableRow().getItem();
            if (isEmpty() || row == null || row.kind() == RowKind.QUESTION_JA) {
                return;
            }
            super.startEdit();
            if (isEditing()) {
                box.getItems().clear();
                box.getItems().add(UNASSIGNED_SPEAKER);
                for (Speaker s : speakersSupplier.get()) {
                    box.getItems().add(s.id());
                }
                box.setValue(row.speakerId() == null ? UNASSIGNED_SPEAKER : row.speakerId());
                setText(null);
                setGraphic(box);
                box.requestFocus();
                box.show();
            }
        }

        @Override
        public void cancelEdit() {
            super.cancelEdit();
            showLabel();
        }

        @Override
        protected void updateItem(String item, boolean empty) {
            super.updateItem(item, empty);
            if (empty) {
                setGraphic(null);
                setText(null);
            } else if (isEditing()) {
                setGraphic(box);
                setText(null);
            } else {
                showLabel();
            }
        }

        private void showLabel() {
            setGraphic(null);
            Row row = getTableRow() == null ? null : getTableRow().getItem();
            if (isEmpty() || row == null || row.kind() == RowKind.QUESTION_JA || row.speakerId() == null) {
                setText("");
            } else {
                setText(namesSupplier.get().getOrDefault(row.speakerId(), row.speakerId()));
            }
        }
    }

    /**
     * 한국어·일본어 글 칸. 다른 칸을 누르거나 스크롤로 셀이 다른 행에 다시 쓰이면 JavaFX는 포커스를 옮기기 전에 편집을 취소한다.
     * 그래서 Esc가 아닌 모든 취소에서 입력을 넘긴다. 그때 셀의 행 번호는 이미 바뀌었을 수 있어 편집을 시작한 행을 함께 넘긴다(D-100).
     */
    static final class EditCell extends TableCell<Row, String> {
        private final TextField field = new TextField();
        private final boolean koColumn;
        private final Consumer<EditCell> onStart;
        private final Consumer<EditCell> onEnd;
        private final BiConsumer<Row, String> onCommit;
        private String shown = "";
        private Row editedRow;

        EditCell(boolean koColumn, Consumer<EditCell> onStart, Consumer<EditCell> onEnd,
                BiConsumer<Row, String> onCommit) {
            this.koColumn = koColumn;
            this.onStart = onStart;
            this.onEnd = onEnd;
            this.onCommit = onCommit;
            field.setOnAction(e -> commitCurrentText());
            // TextField와 표도 Esc를 처리해 편집을 취소한다. 그보다 먼저 버려야 입력이 남지 않는다.
            field.addEventFilter(KeyEvent.KEY_PRESSED, e -> {
                if (e.getCode() == KeyCode.ESCAPE) {
                    discard();
                    e.consume();
                }
            });
            field.focusedProperty().addListener((obs, was, focused) -> {
                if (!focused) {
                    commitCurrentText();
                }
            });
        }

        /** 편집 중이면 끝내고 입력을 남긴다. */
        void commitCurrentText() {
            cancelEdit();
        }

        /** 편집 중이면 끝내고 입력을 버린다. */
        void discard() {
            editedRow = null;
            cancelEdit();
        }

        @Override
        public void startEdit() {
            // TableRow의 행은 방금 확정한 값이 아직 안 들어간 옛 객체일 수 있어 표의 목록에서 가져온다.
            Row row = isEmpty() ? null : getTableView().getItems().get(getIndex());
            if (row == null || koColumn && row.kind() == RowKind.QUESTION_JA) {
                return;
            }
            super.startEdit();
            if (isEditing()) {
                onStart.accept(this);
                editedRow = row;
                field.setText(getItem());
                shown = field.getText();
                setText(null);
                setGraphic(field);
                field.requestFocus();
                field.selectAll();
            }
        }

        @Override
        public void cancelEdit() {
            Row row = editedRow;
            editedRow = null;
            super.cancelEdit();
            showText();
            // 고치지 않았으면 넘기지 않는다. TextField가 줄바꿈을 지우므로 그대로 넘기면 저장된 값이 바뀐다(D-096).
            if (row != null && !field.getText().equals(shown)) {
                onCommit.accept(row, field.getText());
            }
        }

        @Override
        protected void updateItem(String item, boolean empty) {
            super.updateItem(item, empty);
            // 편집 중에는 입력을 덮지 않는다. 다른 행에 다시 쓰이는 셀이면 곧이어 cancelEdit이 불린다.
            if (!isEditing()) {
                showText();
            }
        }

        private void showText() {
            onEnd.accept(this);
            setGraphic(null);
            setText(isEmpty() ? null : getItem());
            if (!koColumn) {
                setStyle(jaCellStyle(isEmpty() || getTableRow() == null ? null : getTableRow().getItem()));
            }
        }
    }
}
