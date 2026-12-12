package com.navneet.executespec.contractsurface;

import java.util.List;
import java.util.function.Function;
import java.util.stream.Stream;

import com.github.javaparser.ast.expr.AnnotationExpr;

/** Spring's type/method HTTP condition composition, independent of source parsing. */
final class SpringHttpMethodCondition {
  private SpringHttpMethodCondition() {}

  static List<String> resolve(
      List<AnnotationExpr> typeMappings,
      AnnotationExpr methodMapping,
      Function<AnnotationExpr, List<String>> parser) {
    List<String> type =
        typeMappings.isEmpty() ? List.of("ANY") : parser.apply(typeMappings.getFirst());
    List<String> method = parser.apply(methodMapping);
    // Spring combines explicit conditions by union. ANY represents its empty condition.
    if (type.contains("ANY")) return method;
    if (method.contains("ANY")) return type;
    return Stream.concat(type.stream(), method.stream()).distinct().sorted().toList();
  }
}
