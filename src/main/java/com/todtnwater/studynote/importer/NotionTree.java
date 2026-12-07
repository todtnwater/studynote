package com.todtnwater.studynote.importer;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/**
 * zip 안 파일 경로 목록으로 Notion 페이지 계층을 만드는 순수 로직 (Spring 의존 없음).
 *
 * <ul>
 * <li>{@code dir/Title id.md} → 페이지, 하위 페이지는 {@code dir/Title id/} 폴더</li>
 * <li>{@code dir/Name id.csv} (또는 {@code _all.csv}, 있으면 우선) → 데이터베이스 페이지, 행 페이지는 {@code dir/Name id/}</li>
 * <li>같은 줄기의 .md와 .csv가 함께 있으면 한 페이지로 합침</li>
 * <li>하위 폴더 이름은 "Title id" 또는 id 없는 "Title" (최신 내보내기)</li>
 * <li>대응 .md/.csv가 없는 폴더는 투명 (안의 페이지가 가장 가까운 상위 페이지/가져오기 위치에 붙음)</li>
 * </ul>
 */
public final class NotionTree {

    public enum Kind {
        PAGE, DATABASE, FOLDER
    }

    public static final class Node {

        private final String folder;
        private String mdPath;
        private String csvPath;
        private String title;
        private String hexId;
        private Node parent;
        private final List<Node> children = new ArrayList<>();
        private Long pageId;

        Node(String folder) {
            this.folder = folder;
        }

        public String folder() {
            return folder;
        }

        public String mdPath() {
            return mdPath;
        }

        public String csvPath() {
            return csvPath;
        }

        public String title() {
            return title;
        }

        public void setTitle(String title) {
            this.title = title;
        }

        public String hexId() {
            return hexId;
        }

        public Node parent() {
            return parent;
        }

        public List<Node> children() {
            return children;
        }

        public Long pageId() {
            return pageId;
        }

        public void setPageId(Long pageId) {
            this.pageId = pageId;
        }

        public Kind kind() {
            if (csvPath != null) {
                return Kind.DATABASE;
            }
            return mdPath != null ? Kind.PAGE : Kind.FOLDER;
        }

        /** 이 노드의 .md/.csv가 들어 있는 폴더 (링크 해석 기준). */
        public String baseDir() {
            return NotionMarkdown.parentDir(folder);
        }

        @Override
        public String toString() {
            return kind() + "(" + title + ", " + folder + ")";
        }
    }

    private final Map<String, Node> byFolder = new LinkedHashMap<>();
    private final Map<String, Node> byPath = new HashMap<>();
    private final Map<String, Node> byPathLower = new HashMap<>();
    private final Map<String, Node> byHexId = new HashMap<>();
    private final List<Node> roots = new ArrayList<>();

    private NotionTree() {
    }

    public static NotionTree build(Collection<String> paths, Consumer<String> warn) {
        NotionTree tree = new NotionTree();
        List<String> sorted = new ArrayList<>(paths);
        sorted.sort(Comparator.naturalOrder());

        for (String path : sorted) {
            String ext = NotionMarkdown.extension(path);
            if (!ext.equals("md")) {
                continue;
            }
            String dir = NotionMarkdown.parentDir(path);
            String stem = NotionMarkdown.stem(path);
            String folder = dir.isEmpty() ? stem : dir + "/" + stem;
            Node node = tree.byFolder.computeIfAbsent(folder, Node::new);
            node.mdPath = path;
        }
        for (String path : sorted) {
            String ext = NotionMarkdown.extension(path);
            if (!ext.equals("csv")) {
                continue;
            }
            String dir = NotionMarkdown.parentDir(path);
            String stem = NotionMarkdown.stem(path);
            boolean all = stem.endsWith("_all");
            String baseStem = all ? stem.substring(0, stem.length() - 4) : stem;
            if (baseStem.isEmpty()) {
                baseStem = stem;
                all = false;
            }
            String folder = dir.isEmpty() ? baseStem : dir + "/" + baseStem;
            Node node = tree.byFolder.computeIfAbsent(folder, Node::new);
            if (node.csvPath == null || all) {
                node.csvPath = path;
            }
            tree.byPath.put(path, node);
            tree.byPathLower.put(path.toLowerCase(Locale.ROOT), node);
        }

        for (Node node : tree.byFolder.values()) {
            NotionMarkdown.NameParts parts = NotionMarkdown.parseName(NotionMarkdown.fileName(node.folder));
            node.hexId = parts.id();
            node.title = NotionMarkdown.clampTitle(parts.title());
            if (node.mdPath != null) {
                tree.byPath.put(node.mdPath, node);
                tree.byPathLower.put(node.mdPath.toLowerCase(Locale.ROOT), node);
            }
            if (node.hexId != null) {
                Node prev = tree.byHexId.putIfAbsent(node.hexId, node);
                if (prev != null && prev != node) {
                    warn.accept("같은 Notion id를 가진 페이지가 여러 개: " + node.title);
                }
            }
        }

        // 하위 폴더 이름: "Title id" 또는 id 없는 "Title" 둘 다 이 페이지의 폴더로 인정
        Map<String, Node> owners = new HashMap<>();
        for (Node node : tree.byFolder.values()) {
            owners.put(node.folder, node);
        }
        for (Node node : tree.byFolder.values()) {
            if (node.hexId == null) {
                continue;
            }
            String dir = NotionMarkdown.parentDir(node.folder);
            String stemNoId = NotionMarkdown.parseName(NotionMarkdown.fileName(node.folder)).title();
            if (stemNoId.isEmpty()) {
                continue;
            }
            String alias = dir.isEmpty() ? stemNoId : dir + "/" + stemNoId;
            Node prev = owners.putIfAbsent(alias, node);
            if (prev != null && prev != node) {
                warn.accept("하위 폴더 '" + stemNoId + "'의 주인 페이지가 여러 개라 처음 것에 붙임");
            }
        }

        // 부모: 가장 가까운 상위 폴더의 주인 페이지. 주인 없는 폴더는 투명(그냥 지나침)
        for (Node node : tree.byFolder.values()) {
            String p = NotionMarkdown.parentDir(node.folder);
            while (!p.isEmpty() && !owners.containsKey(p)) {
                p = NotionMarkdown.parentDir(p);
            }
            Node parent = p.isEmpty() ? null : owners.get(p);
            if (parent == null || parent == node) {
                tree.roots.add(node);
            } else {
                node.parent = parent;
                parent.children.add(node);
            }
        }
        tree.sortByTitle();
        return tree;
    }

    /** 형제끼리 제목 가나다/알파벳 순 (대소문자 무시), 같으면 경로 순. 제목을 바꾼 뒤 다시 호출. */
    public void sortByTitle() {
        Comparator<Node> cmp = Comparator
                .comparing((Node n) -> n.title == null ? "" : n.title, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(n -> n.title == null ? "" : n.title)
                .thenComparing(n -> n.folder);
        roots.sort(cmp);
        for (Node n : byFolder.values()) {
            n.children.sort(cmp);
        }
    }

    public List<Node> roots() {
        return roots;
    }

    public int size() {
        return byFolder.size();
    }

    public boolean isEmpty() {
        return byFolder.isEmpty();
    }

    /** 부모가 자식보다 먼저 오는 순서 (형제 순서 유지). */
    public List<Node> breadthFirst() {
        List<Node> result = new ArrayList<>(byFolder.size());
        Deque<Node> queue = new ArrayDeque<>(roots);
        while (!queue.isEmpty()) {
            Node n = queue.removeFirst();
            result.add(n);
            queue.addAll(n.children);
        }
        return result;
    }

    public Node findByPath(String path) {
        if (path == null) {
            return null;
        }
        Node n = byPath.get(path);
        if (n == null) {
            n = byPathLower.get(path.toLowerCase(Locale.ROOT));
        }
        return n;
    }

    public Node findByHexId(String hexId) {
        return hexId == null ? null : byHexId.get(hexId.toLowerCase(Locale.ROOT));
    }
}
