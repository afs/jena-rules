/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 *
 *   SPDX-License-Identifier: Apache-2.0
 */

package org.seaborne.jena.srl.sys;

import org.apache.jena.graph.Node;
import org.apache.jena.graph.Triple;
import org.apache.jena.sparql.core.Var;
import org.seaborne.jena.srl.Rule;
import org.seaborne.jena.srl.tuples.Tuple;

public class RuleDependencies {

    // See DependencyGraph.edges
    /**
     * Does {@code triple} provide (generate triples) for {@code rule}?
     * <p>
     * Triple ?s :p ?o "mayProvide" for triple ?s :p 123, or :s ?Q ?Z.
     * <p>In other words, can triple1, as a pattern, generate a concrete triple that triple2 matches?
     *
     */
    public static boolean dependsOn(Triple triple, Rule rule) {
        for(Triple headTriple : rule.getHeadTriples() ) {
            if ( dependsOn(triple, headTriple) )
                return true;
        }
        return false;
    }

    /**
     * Does {@code tuple} provide (generate tuples) for {@code triple2}?
     * <p>
     * Triple ?s :p ?o "mayProvide" for triple ?s :p 123, or :s ?Q ?Z.
     * <p>In other words, can triple1, as a pattern, generate a concrete triple that triple2 matches?
     *
     */
    public static boolean dependsOn(Tuple tuple, Rule rule) {
        for(Tuple headTuple : rule.getHeadTuples() ) {
            if ( dependsOn(tuple, headTuple) )
                return true;
        }
        return false;
    }

    /**
     * Does {@code triple1} provide (generate triples) for {@code triple2}?
     * <p>
     * Triple ?s :p ?o "mayProvide" for triple ?s :p 123, or :s ?Q ?Z.
     * <p>In other words, can triple1, as a pattern, generate a concrete triple that triple2 as a template can produce?
     *
     */
    public // Used by RuleEngineBkdNonRecursions
    /*package*/ static boolean dependsOn(Triple triplePattern, Triple tripleTemplate) {
        // Does not consider variable names: e.g. ?x :p ?x
        // but safely returns true as "may provide".
        // Common case: concrete predicates - put first.
        return matches(triplePattern.getPredicate(), tripleTemplate.getPredicate()) &&
               matches(triplePattern.getSubject(), tripleTemplate.getSubject()) &&
               matches(triplePattern.getObject(), tripleTemplate.getObject());
    }

    public // Used by RuleEngineBkdNonRecursions
    /*package*/ static boolean dependsOn(Tuple tuplePattern, Tuple tupleTemplate) {
        if ( tuplePattern.size() != tupleTemplate.size() )
            return false;

        for ( int i = 0 ; i < tuplePattern.size(); i++ ) {
            if ( ! matches(tuplePattern.get(i), tupleTemplate.get(i)) )
                return false;
        }
        return true;
    }

    /**
     * Either node1 is a variable, or node2 is a variable,
     * or they are triple terms whose components match.
     */
    private static boolean matches(Node node1, Node node2) {
        if ( Var.isVar(node1) )
            return true;
        if ( Var.isVar(node2) )
            return true;
        // Replacing variables in a triple pattern includes replacing
        // variables inside triple terms, so two triple terms match if
        // their components match.
        if ( node1.isTripleTerm() && node2.isTripleTerm() )
            return dependsOn(node1.getTriple(), node2.getTriple());
        return node1.sameTermAs(node2);
    }

//    /**
//     * Either node1 is a variable (node2 is a variable or concrete), or concretely matches node2 (i.e. node2 is not a variable)
//     */
//    private static boolean isGeneralizationOf(Node node1, Node node2) {
//        // Order dependent
//        if ( Var.isVar(node1) )
//            return true;
//        return node1.sameTermAs(node2);
//    }
}
