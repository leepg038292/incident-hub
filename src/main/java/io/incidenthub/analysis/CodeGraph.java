package io.incidenthub.analysis;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.NormalAnnotationExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 자바 소스만 읽어 만든 연결 지도: 누가 무엇을 부르고, 어느 메서드가 어느 테이블을 읽고 쓰고 지우는가.
 * 타입은 필드, 매개변수, 지역 변수의 선언으로만 찾는다. 리플렉션, 설정으로 고르는 구현, 엔티티 값을 바꿔
 * 자동 반영되는 갱신은 보이지 않는다. 그래서 여기에 없다고 연결이 없는 것은 아니다.
 */
final class CodeGraph {

    private static final int DEPTH = 5;
    private static final Pattern REPOSITORY = Pattern.compile("\\w*Repository$");
    private static final Pattern JPQL_TABLE = Pattern.compile("(?i)^\\s*(delete\\s+from|update|insert\\s+(?:ignore\\s+)?into)\\s+(\\w+)");

    enum Op { 읽기, 쓰기, 삭제 }

    private static final class Type {
        String name;
        final List<String> parents = new ArrayList<>();
        final Map<String, String> fields = new HashMap<>();
        final Map<String, Method> methods = new LinkedHashMap<>();
        /** 저장소 인터페이스가 다루는 엔티티 */
        String entity;
        /** 엔티티의 테이블 이름 */
        String table;
        /** 이 엔티티를 지우면 함께 지워지는 엔티티 */
        final List<String> cascades = new ArrayList<>();
    }

    private static final class Method {
        final Type owner;
        final String name;
        String mark = "";
        String eventType;
        String query;
        final Set<String> calls = new LinkedHashSet<>();
        final Set<String> publishes = new LinkedHashSet<>();
        final Map<String, Set<Op>> tables = new LinkedHashMap<>();

        Method(Type owner, String name) {
            this.owner = owner;
            this.name = name;
        }

        String id() {
            return owner.name + "." + name;
        }
    }

    private final Map<String, Type> types = new LinkedHashMap<>();
    private final Map<String, Set<String>> callers = new HashMap<>();

    /** sources: 경로 → 내용. 읽지 못하는 파일은 건너뛴다. */
    static CodeGraph of(Map<String, String> sources) {
        CodeGraph graph = new CodeGraph();
        var parser = new JavaParser(new ParserConfiguration()
                .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21));
        List<TypeDeclaration<?>> declarations = new ArrayList<>();
        sources.values().forEach(source -> parser.parse(source).getResult().ifPresent(unit -> {
            unit.findAll(ClassOrInterfaceDeclaration.class).forEach(declarations::add);
            unit.findAll(RecordDeclaration.class).forEach(declarations::add);
        }));
        declarations.forEach(graph::declare);
        declarations.forEach(graph::connect);
        graph.link();
        return graph;
    }

    private void declare(TypeDeclaration<?> declaration) {
        // 이름이 같은 클래스가 여럿이면 하나로 합친다. 연결이 더 보일 수는 있어도 빠지지는 않는다.
        Type type = types.getOrDefault(declaration.getNameAsString(), new Type());
        type.name = declaration.getNameAsString();
        if (declaration instanceof ClassOrInterfaceDeclaration c) {
            List<ClassOrInterfaceType> parents = new ArrayList<>(c.getImplementedTypes());
            parents.addAll(c.getExtendedTypes());
            for (ClassOrInterfaceType parent : parents) {
                type.parents.add(parent.getNameAsString());
                if (c.isInterface() && REPOSITORY.matcher(parent.getNameAsString()).matches()) {
                    parent.getTypeArguments().filter(a -> !a.isEmpty())
                            .ifPresent(a -> type.entity = a.getFirst().orElseThrow().asString());
                }
            }
        }
        if (declaration.isAnnotationPresent("Entity")) {
            type.table = declaration.getAnnotationByName("Table")
                    .map(a -> value(a, "name")).orElse(type.name);
        }
        for (FieldDeclaration field : declaration.getFields()) {
            field.getVariables().forEach(v -> type.fields.put(v.getNameAsString(), raw(v.getTypeAsString())));
            boolean removes = field.getAnnotations().stream().map(AnnotationExpr::toString)
                    .anyMatch(a -> a.contains("orphanRemoval = true")
                            || (a.contains("cascade") && (a.contains("ALL") || a.contains("REMOVE"))));
            if (removes) {
                field.getVariables().forEach(v -> type.cascades.add(element(v.getTypeAsString())));
            }
        }
        for (MethodDeclaration m : declaration.getMethods()) {
            Method method = type.methods.computeIfAbsent(m.getNameAsString(), n -> new Method(type, n));
            if (m.isAnnotationPresent("Scheduled")) {
                method.mark = "[스케줄]";
            }
            if (m.isAnnotationPresent("EventListener") || m.isAnnotationPresent("TransactionalEventListener")) {
                method.mark = m.isAnnotationPresent("Async") ? "[이벤트, 비동기]" : "[이벤트]";
                m.getParameters().stream().findFirst().ifPresent(p -> method.eventType = raw(p.getTypeAsString()));
            }
            if (m.getAnnotations().stream().anyMatch(a -> a.getNameAsString().endsWith("Mapping"))) {
                method.mark = "[HTTP]";
            }
            m.getAnnotationByName("Query").ifPresent(a -> method.query = value(a, "value"));
        }
        types.put(type.name, type);
    }

    private void connect(TypeDeclaration<?> declaration) {
        Type type = types.get(declaration.getNameAsString());
        for (MethodDeclaration m : declaration.getMethods()) {
            Method method = type.methods.get(m.getNameAsString());
            Map<String, String> variables = new HashMap<>(type.fields);
            m.getParameters().forEach(p -> variables.put(p.getNameAsString(), raw(p.getTypeAsString())));
            m.findAll(com.github.javaparser.ast.body.VariableDeclarator.class)
                    .forEach(v -> variables.put(v.getNameAsString(), raw(v.getTypeAsString())));
            for (MethodCallExpr call : m.findAll(MethodCallExpr.class)) {
                String name = call.getNameAsString();
                if (name.equals("publishEvent")) {
                    call.getArguments().stream().filter(Expression::isObjectCreationExpr)
                            .forEach(a -> method.publishes.add(((ObjectCreationExpr) a).getType().getNameAsString()));
                    continue;
                }
                String target = target(call.getScope().orElse(null), type, variables);
                if (target == null) {
                    continue;
                }
                Type called = types.get(target);
                if (called == null) {
                    continue;
                }
                if (called.entity != null) {
                    access(method, called, name);
                } else if (called.methods.containsKey(name)) {
                    method.calls.add(target + "." + name);
                }
            }
        }
    }

    private String target(Expression scope, Type type, Map<String, String> variables) {
        if (scope == null || scope instanceof ThisExpr) {
            return type.name;
        }
        if (scope instanceof NameExpr name) {
            String declared = variables.get(name.getNameAsString());
            return declared != null ? declared : name.getNameAsString();
        }
        if (scope instanceof FieldAccessExpr field && field.getScope() instanceof ThisExpr) {
            return variables.get(field.getNameAsString());
        }
        return null;
    }

    /** 저장소 호출 하나가 어느 테이블에 무엇을 하는지 */
    private void access(Method method, Type repository, String call) {
        String table = tableName(repository.entity);
        Op op = Op.읽기;
        Method declared = repository.methods.get(call);
        Matcher jpql = declared == null || declared.query == null ? null : JPQL_TABLE.matcher(declared.query);
        if (jpql != null && jpql.find()) {
            op = jpql.group(1).toLowerCase().startsWith("delete") ? Op.삭제 : Op.쓰기;
        } else if (call.startsWith("delete") || call.startsWith("remove")) {
            op = Op.삭제;
        } else if (call.startsWith("save") || call.startsWith("insert") || call.startsWith("upsert")
                || call.startsWith("update") || call.startsWith("increment")) {
            op = Op.쓰기;
        }
        method.tables.computeIfAbsent(table, t -> new LinkedHashSet<>()).add(op);
        if (op == Op.삭제) {
            Type entity = types.get(repository.entity);
            if (entity != null) {
                entity.cascades.forEach(c -> method.tables
                        .computeIfAbsent(tableName(c), t -> new LinkedHashSet<>()).add(Op.삭제));
            }
        }
    }

    private String tableName(String entity) {
        Type type = types.get(entity);
        return type == null || type.table == null ? entity : type.table;
    }

    /** 인터페이스 호출은 구현으로 잇고, 발행한 이벤트는 받는 메서드로 잇는다. */
    private void link() {
        List<Method> all = types.values().stream().flatMap(t -> t.methods.values().stream()).toList();
        Map<String, List<String>> implementations = new HashMap<>();
        for (Type type : types.values()) {
            for (String parent : type.parents) {
                type.methods.keySet().forEach(name -> implementations
                        .computeIfAbsent(parent + "." + name, k -> new ArrayList<>()).add(type.name + "." + name));
            }
        }
        for (Method method : all) {
            Set<String> resolved = new LinkedHashSet<>();
            for (String call : method.calls) {
                resolved.addAll(implementations.getOrDefault(call, List.of(call)));
            }
            for (String event : method.publishes) {
                all.stream().filter(m -> event.equals(m.eventType)).forEach(m -> resolved.add(m.id()));
            }
            method.calls.clear();
            method.calls.addAll(resolved);
            resolved.forEach(call -> callers.computeIfAbsent(call, k -> new LinkedHashSet<>()).add(method.id()));
        }
    }

    private Method method(String id) {
        int dot = id.lastIndexOf('.');
        Type type = dot < 0 ? null : types.get(id.substring(0, dot));
        return type == null ? null : type.methods.get(id.substring(dot + 1));
    }

    private String label(String id) {
        Method method = method(id);
        return method == null || method.mark.isEmpty() ? id : id + " " + method.mark;
    }

    /** 부르는 쪽을 끝까지 따라간 경로들 */
    private List<String> callerChains(String id) {
        List<String> chains = new ArrayList<>();
        walk(id, label(id), new LinkedHashSet<>(Set.of(id)), chains);
        return chains;
    }

    private void walk(String id, String chain, Set<String> seen, List<String> chains) {
        List<String> next = callers.getOrDefault(id, Set.of()).stream().filter(c -> !seen.contains(c)).toList();
        if (next.isEmpty() || seen.size() >= DEPTH) {
            if (chains.size() < 6) {
                chains.add(chain);
            }
            return;
        }
        for (String caller : next) {
            seen.add(caller);
            walk(caller, chain + " ← " + label(caller), seen, chains);
            seen.remove(caller);
        }
    }

    /** 이 메서드와 여기서 이어지는 호출이 다루는 테이블 */
    private Map<String, Set<Op>> reach(String id) {
        Map<String, Set<Op>> tables = new LinkedHashMap<>();
        reach(id, 0, new LinkedHashSet<>(), tables);
        return tables;
    }

    private void reach(String id, int depth, Set<String> seen, Map<String, Set<Op>> tables) {
        Method method = method(id);
        if (method == null || depth > DEPTH || !seen.add(id)) {
            return;
        }
        method.tables.forEach((table, ops) -> tables.computeIfAbsent(table, t -> new LinkedHashSet<>()).addAll(ops));
        method.calls.forEach(call -> reach(call, depth + 1, seen, tables));
    }

    private static String describe(Map<String, Set<Op>> tables) {
        List<String> parts = new ArrayList<>();
        tables.forEach((table, ops) -> parts.add(table + "(" + String.join("·", ops.stream().map(Op::name).toList()) + ")"));
        return String.join(", ", parts);
    }

    /** 스택트레이스에 나온 메서드들(터진 곳이 먼저)을 기준으로 처음에 보여줄 것 */
    String around(List<String> frames) {
        List<String> known = frames.stream().filter(f -> method(f) != null).distinct().toList();
        if (known.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder("[코드 연결 — 소스에서 계산. ← 는 '이것이 부름']\n");
        callerChains(known.getFirst()).forEach(chain -> out.append(chain).append('\n'));

        Map<String, Set<Op>> path = new LinkedHashMap<>();
        known.forEach(f -> reach(f).forEach((t, ops) -> path.computeIfAbsent(t, k -> new LinkedHashSet<>()).addAll(ops)));
        if (path.isEmpty()) {
            return out.toString();
        }
        out.append("[실패한 경로가 다루는 테이블] ").append(describe(path)).append('\n');

        // 경로가 읽거나 쓰는 테이블의 행을 다른 곳에서 지우는가. 지운다면 함께 지우는 것과 남는 것을 보여준다.
        Set<String> deleters = new LinkedHashSet<>();
        types.values().forEach(t -> t.methods.values().forEach(m -> {
            boolean deletes = m.tables.entrySet().stream()
                    .anyMatch(e -> path.containsKey(e.getKey()) && e.getValue().contains(Op.삭제));
            if (deletes && !known.contains(m.id())) {
                deleters.add(m.id());
            }
        }));
        // 이 경로의 테이블을 많이 지우는 곳부터
        deleters.stream().sorted(Comparator.comparingLong((String id) ->
                        reach(id).entrySet().stream()
                                .filter(e -> path.containsKey(e.getKey()) && e.getValue().contains(Op.삭제)).count())
                .reversed()).limit(5).forEach(id -> {
            Set<String> deleted = new LinkedHashSet<>();
            reach(id).forEach((t, ops) -> {
                if (ops.contains(Op.삭제)) {
                    deleted.add(t);
                }
            });
            out.append("[지우는 곳] ").append(callerChains(id).getFirst()).append(" 는 ")
                    .append(String.join(", ", deleted)).append(" 를 지움");
            List<String> kept = path.keySet().stream().filter(t -> !deleted.contains(t)).toList();
            if (!kept.isEmpty()) {
                out.append(". 이 경로의 테이블 중 지우지 않는 것: ").append(String.join(", ", kept));
            }
            out.append('\n');
        });
        return out.toString();
    }

    /** 모델이 조회: "클래스.메서드" */
    String calls(String id) {
        Method method = method(id);
        if (method == null) {
            return "(그런 메서드가 없음. 클래스.메서드 형식)";
        }
        StringBuilder out = new StringBuilder("부르는 쪽:\n");
        callerChains(id).forEach(chain -> out.append(chain).append('\n'));
        out.append("부르는 것: ").append(String.join(", ", method.calls.stream().map(this::label).toList())).append('\n');
        out.append("이어지는 테이블: ").append(describe(reach(id)));
        return out.toString();
    }

    /** 모델이 조회: 테이블이나 엔티티 이름 */
    String table(String name) {
        String table = tableName(name);
        StringBuilder out = new StringBuilder();
        types.values().forEach(t -> t.methods.values().forEach(m -> {
            Set<Op> ops = m.tables.get(table);
            if (ops != null) {
                out.append(String.join("·", ops.stream().map(Op::name).toList())).append(": ")
                        .append(callerChains(m.id()).getFirst()).append('\n');
            }
        }));
        return out.isEmpty() ? "(이 테이블을 다루는 코드를 찾지 못함)" : out.toString();
    }

    private static String value(AnnotationExpr annotation, String key) {
        Expression expression = null;
        if (annotation instanceof NormalAnnotationExpr normal) {
            expression = normal.getPairs().stream().filter(p -> p.getNameAsString().equals(key))
                    .map(p -> p.getValue()).findFirst().orElse(null);
        } else if (annotation.isSingleMemberAnnotationExpr() && key.equals("value")) {
            expression = annotation.asSingleMemberAnnotationExpr().getMemberValue();
        }
        return expression == null ? null : literal(expression);
    }

    /** "a " + "b" 나 텍스트 블록을 글로 */
    private static String literal(Expression expression) {
        if (expression.isStringLiteralExpr()) {
            return expression.asStringLiteralExpr().asString();
        }
        if (expression.isTextBlockLiteralExpr()) {
            return expression.asTextBlockLiteralExpr().stripIndent();
        }
        if (expression.isBinaryExpr()) {
            return literal(expression.asBinaryExpr().getLeft()) + literal(expression.asBinaryExpr().getRight());
        }
        return "";
    }

    private static String raw(String type) {
        // 패키지까지 적은 타입도 있다.
        return type.replaceAll("<.*", "").replaceAll("^(?:[a-z]\\w*\\.)+", "");
    }

    private static String element(String type) {
        return type.contains("<") ? type.substring(type.indexOf('<') + 1, type.lastIndexOf('>')) : type;
    }
}
