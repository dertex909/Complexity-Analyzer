/*
 * Complexity Analyzer
 * Copyright (C) 2025-2026 dertex909
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package org.complexityanalyzer.command.util;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.RedirectModifier;
import com.mojang.brigadier.SingleRedirectModifier;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.ArgumentBuilder;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.CommandNode;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.ResourceLocationArgument;
import net.minecraft.resources.ResourceLocation;
import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;

public final class Com extends LiteralArgumentBuilder<CommandSourceStack> {
    private Com(String literal) {
        super(literal);
    }

    public static Com lit(String name) {
        return new Com(name);
    }

    public static Com lit(String name, Command<CommandSourceStack> exec) {
        return new Com(name).executes(exec);
    }

    public static <A> Com lit(String name, Param<A> a, Fn1<A> fn) {
        return new Com(name).then(a, fn);
    }

    public static Com op(String name) {
        return new Com(name).requires(s -> s.hasPermission(2));
    }

    public static Com op(String name, Command<CommandSourceStack> exec) {
        return op(name).executes(exec);
    }

    public static <A> Com op(String name, Param<A> a, Fn1<A> fn) {
        return op(name).then(a, fn);
    }

    public static <T> Arg<T> arg(Param<T> p) {
        return new Arg<>(p);
    }

    public static <A> Arg<A> arg(Param<A> a, Fn1<A> fn) {
        return arg(a).exec(a, fn);
    }

    @Override
    protected Com getThis() {
        return this;
    }

    @Override
    public Com then(ArgumentBuilder<CommandSourceStack, ?> arg) {
        super.then(arg);
        return this;
    }

    @Override
    public Com then(CommandNode<CommandSourceStack> arg) {
        super.then(arg);
        return this;
    }

    @Override
    public Com executes(Command<CommandSourceStack> cmd) {
        super.executes(cmd);
        return this;
    }

    @Override
    public Com requires(Predicate<CommandSourceStack> req) {
        super.requires(req);
        return this;
    }

    public Com then(String lit, Command<CommandSourceStack> exec) {
        return then(lit(lit, exec));
    }

    public <A> Com then(String lit, Param<A> a, Fn1<A> fn) {
        return then(lit(lit, a, fn));
    }

    public <A> Com then(Param<A> a, Fn1<A> fn) {
        return then(arg(a, fn));
    }

    public Com thenOp(String lit, Command<CommandSourceStack> exec) {
        return then(op(lit, exec));
    }

    public <A> Com thenOp(String lit, Param<A> a, Fn1<A> fn) {
        return then(op(lit, a, fn));
    }

    public <A> Com exec(Param<A> a, Fn1<A> fn) {
        return executes(ctx -> fn.run(ctx, a.get(ctx)));
    }

    public <A, B> Com exec(Param<A> a, Param<B> b, Fn2<A, B> fn) {
        return executes(ctx -> fn.run(ctx, a.get(ctx), b.get(ctx)));
    }

    public <A, B, C> Com exec(Param<A> a, Param<B> b, Param<C> c, Fn3<A, B, C> fn) {
        return executes(ctx -> fn.run(ctx, a.get(ctx), b.get(ctx), c.get(ctx)));
    }

    @FunctionalInterface
    public interface Getter<T> {
        T get(CommandContext<CommandSourceStack> ctx, String name) throws CommandSyntaxException;
    }

    @FunctionalInterface
    public interface Fn1<A> {
        int run(CommandContext<CommandSourceStack> ctx, A a) throws CommandSyntaxException;
    }

    @FunctionalInterface
    public interface Fn2<A, B> {
        int run(CommandContext<CommandSourceStack> ctx, A a, B b) throws CommandSyntaxException;
    }

    @FunctionalInterface
    public interface Fn3<A, B, C> {
        int run(CommandContext<CommandSourceStack> ctx, A a, B b, C c) throws CommandSyntaxException;
    }

    public static final class Arg<T> extends ArgumentBuilder<CommandSourceStack, Arg<T>> {
        private final RequiredArgumentBuilder<CommandSourceStack, T> inner;

        private Arg(Param<T> p) {
            this.inner = Commands.argument(p.name(), p.type());
            if (p.suggestions() != null) inner.suggests(p.suggestions());
        }

        @Override
        protected Arg<T> getThis() {
            return this;
        }

        @Override
        public ArgumentCommandNode<CommandSourceStack, T> build() {
            return inner.build();
        }

        @Override
        public Arg<T> then(ArgumentBuilder<CommandSourceStack, ?> arg) {
            inner.then(arg);
            return this;
        }

        @Override
        public Arg<T> then(CommandNode<CommandSourceStack> arg) {
            inner.then(arg);
            return this;
        }

        @Override
        public Collection<CommandNode<CommandSourceStack>> getArguments() {
            return inner.getArguments();
        }

        @Override
        public Arg<T> executes(Command<CommandSourceStack> cmd) {
            inner.executes(cmd);
            return this;
        }

        @Override
        public Command<CommandSourceStack> getCommand() {
            return inner.getCommand();
        }

        @Override
        public Arg<T> requires(Predicate<CommandSourceStack> req) {
            inner.requires(req);
            return this;
        }

        @Override
        public Predicate<CommandSourceStack> getRequirement() {
            return inner.getRequirement();
        }

        @Override
        public Arg<T> redirect(CommandNode<CommandSourceStack> target) {
            inner.redirect(target);
            return this;
        }

        @Override
        public Arg<T> redirect(CommandNode<CommandSourceStack> target, SingleRedirectModifier<CommandSourceStack> modifier) {
            inner.redirect(target, modifier);
            return this;
        }

        @Override
        public Arg<T> fork(CommandNode<CommandSourceStack> target, RedirectModifier<CommandSourceStack> modifier) {
            inner.fork(target, modifier);
            return this;
        }

        @Override
        public Arg<T> forward(CommandNode<CommandSourceStack> target, RedirectModifier<CommandSourceStack> modifier, boolean fork) {
            inner.forward(target, modifier, fork);
            return this;
        }

        @Override
        public CommandNode<CommandSourceStack> getRedirect() {
            return inner.getRedirect();
        }

        @Override
        public RedirectModifier<CommandSourceStack> getRedirectModifier() {
            return inner.getRedirectModifier();
        }

        @Override
        public boolean isFork() {
            return inner.isFork();
        }

        public Arg<T> suggests(SuggestionProvider<CommandSourceStack> provider) {
            inner.suggests(provider);
            return this;
        }

        public Arg<T> then(String lit, Command<CommandSourceStack> exec) {
            return then(lit(lit, exec));
        }

        public <A> Arg<T> then(String lit, Param<A> a, Fn1<A> fn) {
            return then(lit(lit, a, fn));
        }

        public <A> Arg<T> then(Param<A> a, Fn1<A> fn) {
            return then(arg(a, fn));
        }

        public Arg<T> thenOp(String lit, Command<CommandSourceStack> exec) {
            return then(op(lit, exec));
        }

        public <A> Arg<T> thenOp(String lit, Param<A> a, Fn1<A> fn) {
            return then(op(lit, a, fn));
        }

        public <A> Arg<T> exec(Param<A> a, Fn1<A> fn) {
            return executes(ctx -> fn.run(ctx, a.get(ctx)));
        }

        public <A, B> Arg<T> exec(Param<A> a, Param<B> b, Fn2<A, B> fn) {
            return executes(ctx -> fn.run(ctx, a.get(ctx), b.get(ctx)));
        }

        public <A, B, C> Arg<T> exec(Param<A> a, Param<B> b, Param<C> c, Fn3<A, B, C> fn) {
            return executes(ctx -> fn.run(ctx, a.get(ctx), b.get(ctx), c.get(ctx)));
        }
    }

    public record Param<T>(String name, ArgumentType<T> type,
                           @Nullable SuggestionProvider<CommandSourceStack> suggestions,
                           Getter<T> getter) implements SuggestionProvider<CommandSourceStack> {
        public static Param<ResourceLocation> id(String name, @Nullable SuggestionProvider<CommandSourceStack> suggestions) {
            return new Param<>(name, ResourceLocationArgument.id(), suggestions, ResourceLocationArgument::getId);
        }

        public static Param<String> word(String name, @Nullable SuggestionProvider<CommandSourceStack> suggestions) {
            return new Param<>(name, StringArgumentType.word(), suggestions, StringArgumentType::getString);
        }

        public static Param<Integer> integer(String name, int min, int max) {
            return new Param<>(name, IntegerArgumentType.integer(min, max), null, IntegerArgumentType::getInteger);
        }

        public static Param<Boolean> bool(String name) {
            return new Param<>(name, BoolArgumentType.bool(), null, BoolArgumentType::getBool);
        }

        public Param<T> named(String newName) {
            return new Param<>(newName, type, suggestions, getter);
        }

        public T get(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
            return getter.get(ctx, name);
        }

        @Override
        public CompletableFuture<Suggestions> getSuggestions(CommandContext<CommandSourceStack> ctx, SuggestionsBuilder builder) throws CommandSyntaxException {
            return suggestions != null ? suggestions.getSuggestions(ctx, builder) : Suggestions.empty();
        }
    }
}